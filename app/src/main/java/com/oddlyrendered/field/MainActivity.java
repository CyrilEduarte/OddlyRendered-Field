package com.oddlyrendered.field;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.usb.*;
import android.os.Bundle;
import android.os.Build;
import android.os.SystemClock;
import android.view.WindowManager;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Field monitor USB engine. All PTP traffic, including read-only properties, runs on one worker. */
public class MainActivity extends Activity {
    private static final String USB_PERMISSION = "com.oddlyrendered.field.USB";
    private static final int GET_INFO=0x1001, OPEN=0x1002, CLOSE=0x1003, GET_PROP=0x1015;
    private static final int START_LV=0x9201, END_LV=0x9202, GET_LV=0x9203;
    private static final int READY=0x90c8, CAPTURE_CARD=0x9207;
    private static final int OK=0x2001, BUSY=0x2019, ALREADY_OPEN=0x201e;
    private static final int MAX_CONTAINER=32*1024*1024;
    private static final int MAX_RECOVERY=2;
    private UsbManager manager;
    private final ScheduledThreadPoolExecutor io = new ScheduledThreadPoolExecutor(1);
    private final AtomicBoolean captureQueued = new AtomicBoolean();
    private final StringBuilder logs = new StringBuilder();
    private final Set<Integer> operations = new HashSet<>();
    private volatile boolean destroyed;
    private FieldUi ui;
    private final Set<Integer> properties = new HashSet<>();
    private final Set<Integer> unavailableProperties = new HashSet<>();
    private ScheduledFuture<?> propertyJob;
    private boolean readProperties=true;
    private int nextProperty;
    private UsbDevice device;
    private UsbDeviceConnection connection;
    private UsbInterface ptpInterface;
    private UsbEndpoint in, out;
    private int tx, reconnects, busyFrames, goodFrames, decodeFailures;
    private boolean session, cameraLive, wantLive, badTransport, capturing;
    private String pendingPermission;
    private ScheduledFuture<?> frameJob, recoveryJob;
    private final byte[] rx = new byte[16384];
    private int rxPos, rxEnd;
    private long fpsSince;
    private int fpsFrames;
    private String model = "Nikon D3400";

    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            if (!USB_PERMISSION.equals(i.getAction())) return;
            final UsbDevice granted = usbDevice(i);
            submit(() -> {
                pendingPermission = null;
                if (granted != null && i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED,false)
                        && manager.hasPermission(granted)) {
                    connect(granted, false);
                } else {
                    log("USB access denied. Tap Connect to retry.");
                    state("USB permission required");
                }
            });
        }
    };
    private final BroadcastReceiver deviceReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            final UsbDevice changed = usbDevice(i);
            if (!isCamera(changed)) return;
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(i.getAction())) {
                submit(() -> {
                    if (changed.getDeviceName().equals(pendingPermission)) pendingPermission=null;
                    if (device != null && device.getDeviceName().equals(changed.getDeviceName())) {
                        log("USB camera detached; preview paused. Will resume after reconnect if requested.");
                        cancelFrame(); cancelRecovery(); release(false);
                        state("Camera unplugged");
                    }
                });
            } else if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(i.getAction())) {
                submit(() -> selectCamera(changed, false));
            }
        }
    };
    @SuppressWarnings("deprecation")
    private UsbDevice usbDevice(Intent i) {
        return i == null ? null : (UsbDevice)i.getParcelableExtra(UsbManager.EXTRA_DEVICE);
    }
    private boolean isCamera(UsbDevice d) {
        return d != null && d.getVendorId()==0x04b0 && d.getProductId()==0x043d;
    }
    private void submit(Runnable r) {
        if (!destroyed) try { io.execute(r); } catch (RejectedExecutionException ignored) {}
    }

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        manager=(UsbManager)getSystemService(USB_SERVICE);
        io.setRemoveOnCancelPolicy(true);
        IntentFilter permission = new IntentFilter(USB_PERMISSION);
        IntentFilter usb = new IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        usb.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver,permission,Context.RECEIVER_NOT_EXPORTED);
            registerReceiver(deviceReceiver,usb,Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(permissionReceiver,permission);
            registerReceiver(deviceReceiver,usb);
        }
        ui=new FieldUi(this,new FieldUi.Actions() {
            @Override public void connect() { submit(() -> {
                reconnects=0; cancelRecovery(); selectCamera(findCamera(),true);
            }); }
            @Override public void startLive() {submit(() -> {
                wantLive=true; reconnects=0;
                if(session) beginLive(); else selectCamera(findCamera(),false);
            });}
            @Override public void stopLive() {submit(() -> {
                wantLive=false;cancelFrame();
                if(session) try {endLive();state(model+" • connected");}
                catch(IOException e) {fail(e);}
            });}
            @Override public void capture() {
                if(captureQueued.compareAndSet(false,true)) submit(() -> {
                    try { MainActivity.this.capture(); }
                    finally { captureQueued.set(false); }
                });
            }
            @Override public void readings(boolean enabled) {submit(() -> {
                readProperties=enabled;cancelProperties();unavailableProperties.clear();nextProperty=0;
                log("Read-only camera property polling "+(enabled?"enabled":"disabled"));
                if(enabled) {scheduleProperties(500);} else clearReadouts();
            });}
            @Override public String logs() {synchronized(logs){return logs.toString();}}
            @Override public void shareLogs() {
                Intent i=new Intent(Intent.ACTION_SEND);i.setType("text/plain");
                synchronized(logs){i.putExtra(Intent.EXTRA_TEXT,logs.toString());}
                startActivity(Intent.createChooser(i,"Diagnostic logs"));
            }
        });
        setContentView(ui.view());
        ui.immersive();
        log("Field v0.1.0 • manual focus / SD card capture. Video mode is monitoring only.");
        handleIntent(getIntent());
    }
    @Override public void onNewIntent(Intent i) {
        super.onNewIntent(i); setIntent(i); handleIntent(i);
    }
    private void handleIntent(Intent i) {
        UsbDevice attached=usbDevice(i);
        submit(() -> selectCamera(isCamera(attached)?attached:findCamera(),false));
    }
    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if(focused && ui!=null && !destroyed)ui.immersive();
    }
    private void state(String s) {
        final boolean connected=session, live=cameraLive, busy=capturing,
            supported=session && operations.contains(CAPTURE_CARD);
        if(!destroyed && ui!=null) runOnUiThread(() -> ui.setState(s,connected,live,busy,supported));
    }
    private void notice(String s) {
        if(!destroyed && ui!=null)runOnUiThread(() -> ui.notice(s));
    }
    private void log(String s) {
        synchronized(logs) {
            logs.append(s).append('\n');
            if(logs.length()>32000)logs.delete(0,logs.length()-28000);
        }
    }
    private void clearReadouts() {
        if(!destroyed && ui!=null)runOnUiThread(() -> ui.clearReadouts());
    }
    private void displayReadout(int id,String value) {
        if(!destroyed && ui!=null)runOnUiThread(() -> ui.readout(id,value));
    }
    private void cancelProperties() {
        if(propertyJob!=null){propertyJob.cancel(false);propertyJob=null;}
    }
    private void scheduleProperties(long delay) {
        cancelProperties();
        if(session && readProperties && operations.contains(GET_PROP) && !destroyed)
            propertyJob=io.schedule(this::pollProperty,delay,TimeUnit.MILLISECONDS);
    }
    private void pollProperty() {
        propertyJob=null;
        if(!session || !readProperties || destroyed)return;
        // Never interfere with an explicitly requested still capture.
        if(capturing || captureQueued.get()){scheduleProperties(800);return;}
        int prop=0;
        for(int i=0;i<CameraReadout.ORDER.length;i++){
            int candidate=CameraReadout.ORDER[nextProperty++ % CameraReadout.ORDER.length];
            if(properties.contains(candidate) && !unavailableProperties.contains(candidate)){
                prop=candidate;break;
            }
        }
        if(prop==0)return;
        try {
            byte[] value=command(GET_PROP,prop);
            displayReadout(prop,CameraReadout.format(prop,value));
        }catch(PtpError e){
            // A rejected property is not a broken session. Skip permanent rejections.
            displayReadout(prop,CameraReadout.UNKNOWN);
            if(e.code!=BUSY && e.code!=0xa00b){
                unavailableProperties.add(prop);
                log(String.format(Locale.US,"Read-only prop %04x unavailable: %s",prop,e.getMessage()));
            }
        }catch(IOException | RuntimeException e){
            // Reading properties is optional. Protect the proven LV path if a new read stalls USB.
            if(findCamera()!=null){
                readProperties=false;
                clearReadouts();
                if(!destroyed && ui!=null)runOnUiThread(() -> ui.readingsDisabled());
                log("Property polling disabled after transport error; use Settings to re-enable.");
                notice("Camera readings paused • attempting recovery");
            }
            // A physical unplug is expected; keep the user's readout preference.
            fail(e);
            return;
        }
        // One property at a time, not a burst of commands between video frames.
        scheduleProperties(1300);
    }
    private UsbDevice findCamera() {
        for (UsbDevice d:manager.getDeviceList().values()) if (isCamera(d)) return d;
        return null;
    }
    private void selectCamera(UsbDevice d,boolean reset) {
        if (destroyed) return;
        if (!isCamera(d)) { state("Waiting for D3400"); return; }
        if (!manager.hasPermission(d)) {
            if (d.getDeviceName().equals(pendingPermission)) return;
            pendingPermission=d.getDeviceName();
            state("Waiting for USB permission");
            log("Requesting USB access. Android controls permission on each new attachment.");
            try {
                Intent request=new Intent(USB_PERMISSION).setPackage(getPackageName());
                manager.requestPermission(d,PendingIntent.getBroadcast(this,0,request,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE));
            } catch (RuntimeException e) { pendingPermission=null; log("Permission request: "+e); }
            return;
        }
        pendingPermission=null;
        if (session && !reset && device!=null && device.getDeviceName().equals(d.getDeviceName())) return;
        // Initial permission/attach events may be duplicated; never open a second session.
        connect(d,reset);
    }

    private void cancelFrame() {
        if (frameJob!=null) { frameJob.cancel(false); frameJob=null; }
    }
    private void cancelRecovery() {
        if (recoveryJob!=null) { recoveryJob.cancel(false); recoveryJob=null; }
    }
    private void connect(UsbDevice d, boolean reset) {
        if (destroyed || !isCamera(d) || !manager.hasPermission(d)) return;
        if (session && !reset && device!=null && device.getDeviceName().equals(d.getDeviceName())) return;
        cancelFrame(); cancelRecovery();
        boolean recovering=reset || reconnects>0;
        release(true);
        device=d;
        try {
            if (!manager.getDeviceList().containsKey(d.getDeviceName())) throw new IOException("Camera detached");
            for (int j=0;j<d.getInterfaceCount();j++) {
                UsbInterface candidate=d.getInterface(j);
                if (candidate.getInterfaceClass()!=UsbConstants.USB_CLASS_STILL_IMAGE) continue;
                UsbEndpoint read=null,write=null;
                for (int k=0;k<candidate.getEndpointCount();k++) {
                    UsbEndpoint e=candidate.getEndpoint(k);
                    if(e.getType()==UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        if(e.getDirection()==UsbConstants.USB_DIR_IN) read=e; else write=e;
                    }
                }
                if (read!=null && write!=null) {ptpInterface=candidate;in=read;out=write;break;}
            }
            if (ptpInterface==null) throw new IOException("No PTP interface");
            connection=manager.openDevice(d);
            if (connection==null || !connection.claimInterface(ptpInterface,true))
                throw new IOException("Could not claim PTP interface");
            badTransport=false; rxPos=rxEnd=tx=0;
            state("Connecting"); log(String.format(Locale.US,"USB %04x:%04x",d.getVendorId(),d.getProductId()));
            if(recovering) drainStaleInput();
            parseInfo(command(GET_INFO));
            tx=0;
            try { command(OPEN,1); }
            catch(PtpError e) {
                if(e.code!=ALREADY_OPEN) throw e;
                log("Existing PTP session; attempting close and reopen");
                try { command(CLOSE); } catch(PtpError closeError) {
                    if(closeError.code!=0x2003) throw closeError;
                }
                tx=0; command(OPEN,1);
            }
            session=true; cameraLive=false;
            log("PTP session ready");
            if (recovering && operations.contains(END_LV)) {
                // A previous application/connection may have left live view running.
                try { command(END_LV); } catch(PtpError e) { log("Previous live-view cleanup: "+e.getMessage()); }
            }
            state(model+" • connected");
            if(wantLive) beginLive();
            else reconnects=0;
            if(session) scheduleProperties(1700);
        } catch(IOException | RuntimeException e) { fail(e); }
    }
    private void drainStaleInput() {
        int count=0;
        long deadline=SystemClock.elapsedRealtime()+800;
        while(SystemClock.elapsedRealtime()<deadline && !destroyed) {
            int n=connection.bulkTransfer(in,rx,rx.length,100);
            if(n<0) break;
            if(n>0) count+=n;
        }
        rxPos=rxEnd=0;
        if(count>0) log("Recovery discarded "+count+" bytes from an incomplete previous transaction.");
    }
    private void release(boolean graceful) {
        cancelFrame();cancelProperties();clearReadouts();
        unavailableProperties.clear();nextProperty=0;
        if(connection!=null) {
            if(graceful && session && !badTransport) {
                try { if(cameraLive) command(END_LV); } catch(IOException ignored) {}
                try { if(!badTransport) command(CLOSE); } catch(IOException ignored) {}
            }
            if(ptpInterface!=null) try {connection.releaseInterface(ptpInterface);} catch(RuntimeException ignored){}
            try {connection.close();} catch(RuntimeException ignored){}
        }
        connection=null; ptpInterface=null; in=null; out=null; device=null;
        session=false; cameraLive=false; rxPos=rxEnd=tx=0; badTransport=false;
    }
    private void fail(Exception e) {
        log("Connection/operation error: "+e);
        if(destroyed) {release(false);return;}
        boolean wasBad=badTransport;
        release(!wasBad);
        if(findCamera()==null) {state("Camera unplugged • waiting");return;}
        if(reconnects>=MAX_RECOVERY) {
            state("Recovery stopped • tap Connect / reset");
            log("Automatic retries exhausted. Try Connect / reset, then reconnect cable if necessary.");
            return;
        }
        int attempt=++reconnects;
        log("Soft reconnect attempt "+attempt+"/"+MAX_RECOVERY);
        state("Recovering connection");
        cancelRecovery();
        recoveryJob=io.schedule(() -> {
            recoveryJob=null;
            UsbDevice d=findCamera();
            if(d==null) {state("Waiting for camera");return;}
            if(!manager.hasPermission(d)) {state("USB permission needed • tap Connect");return;}
            connect(d,true);
        },900L*attempt,TimeUnit.MILLISECONDS);
    }

    private static ByteBuffer le(byte[] b) {return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN);}
    private static class PtpError extends IOException {
        final int code;
        PtpError(int op,int code) {
            super(String.format(Locale.US,"PTP %04x response %04x",op,code)); this.code=code;
        }
    }
    private byte[] command(int op,int... params) throws IOException {
        if(connection==null || badTransport) throw new IOException("Transport unavailable");
        int id=(op==OPEN || (!session && op==GET_INFO)) ? 0 : ++tx;
        try {
            ByteBuffer request=ByteBuffer.allocate(12+4*params.length).order(ByteOrder.LITTLE_ENDIAN);
            request.putInt(request.capacity()).putShort((short)1).putShort((short)op).putInt(id);
            for(int p:params) request.putInt(p);
            if(connection.bulkTransfer(out,request.array(),request.capacity(),3000)!=request.capacity())
                throw new IOException("USB write failed");
            byte[] data=null;
            for(int containers=0;containers<8;containers++) {
                byte[] packet=readContainer(op==CAPTURE_CARD?20000:op==GET_PROP?3500:12000);
                ByteBuffer h=le(packet);
                h.getInt(); int type=h.getShort()&0xffff,code=h.getShort()&0xffff,tid=h.getInt();
                if(type==4) {log(String.format(Locale.US,"PTP event %04x",code));continue;}
                if(tid!=id) throw new IOException(String.format(Locale.US,
                    "Transaction mismatch: op %04x expected %d got %d type %d code %04x",op,id,tid,type,code));
                if(type==2) {
                    if(code!=op || data!=null) throw new IOException("Unexpected PTP data container");
                    data=Arrays.copyOfRange(packet,12,packet.length);
                } else if(type==3) {
                    if(code!=OK) throw new PtpError(op,code);
                    return data==null?new byte[0]:data;
                } else throw new IOException("Unexpected PTP container type "+type);
            }
            throw new IOException("Missing PTP response");
        } catch(PtpError e) {throw e;}
        catch(IOException | RuntimeException e) {
            badTransport=true;
            throw new IOException(String.format(Locale.US,"PTP %04x tx %d: %s",op,id,e.getMessage()),e);
        }
    }
    // USB transfer boundaries are not PTP container boundaries. Preserve surplus bytes,
    // ignore zero-length packets, and finish the current transaction before sending another.
    private byte[] readContainer(int timeoutMs) throws IOException {
        long deadline=SystemClock.elapsedRealtime()+timeoutMs;
        byte[] header=new byte[12]; readExact(header,0,12,deadline);
        int len=le(header).getInt();
        if(len<12 || len>MAX_CONTAINER) throw new IOException("Invalid PTP container size "+len);
        byte[] result=new byte[len]; System.arraycopy(header,0,result,0,12);
        readExact(result,12,len-12,deadline); return result;
    }
    private void readExact(byte[] target,int offset,int amount,long deadline) throws IOException {
        int copied=0;
        while(copied<amount) {
            if(SystemClock.elapsedRealtime()>=deadline)
                throw new IOException("USB receive timeout, received "+copied+"/"+amount+" bytes");
            if(rxPos>=rxEnd) {
                int n=connection.bulkTransfer(in,rx,rx.length,1000);
                if(n<=0) {
                    if(n==0) SystemClock.sleep(5);
                    if(device==null || !manager.getDeviceList().containsKey(device.getDeviceName()))
                        throw new IOException("USB camera detached");
                    continue;
                }
                rxPos=0; rxEnd=n;
            }
            int take=Math.min(amount-copied,rxEnd-rxPos);
            System.arraycopy(rx,rxPos,target,offset+copied,take); rxPos+=take; copied+=take;
        }
    }
    private String ptpString(ByteBuffer b) {
        int count=b.get()&0xff; StringBuilder s=new StringBuilder();
        for(int i=0;i<count;i++) {char c=b.getChar();if(c!=0)s.append(c);}
        return s.toString();
    }
    private void parseInfo(byte[] a) throws IOException {
        try {
            ByteBuffer b=le(a); b.getShort(); b.getInt(); b.getShort(); ptpString(b); b.getShort();
            int n=b.getInt(); operations.clear();properties.clear();
            if(n<0 || n>b.remaining()/2) throw new IOException("Invalid PTP operations list");
            for(int i=0;i<n;i++) operations.add(b.getShort()&0xffff);
            log("Operations: "+operations.size()+"; live view="+operations.contains(GET_LV)
                +"; card capture="+operations.contains(CAPTURE_CARD)+"; movie start="+operations.contains(0x920a));
            for(int i=0;i<4;i++) {
                int count=b.getInt();
                if(count<0 || count>b.remaining()/2) throw new IOException("Invalid PTP property list");
                if(i==1) {
                    StringBuilder props=new StringBuilder();
                    for(int j=0;j<count;j++) {
                        int prop=b.getShort()&0xffff;
                        properties.add(prop);props.append(String.format(Locale.US,"%04x ",prop));
                    }
                    log("Properties: "+props);
                } else b.position(b.position()+count*2);
            }
            String maker=ptpString(b); model=ptpString(b);
            log("Manufacturer: "+maker+" / Model: "+model);
        } catch(RuntimeException e) {throw new IOException("Invalid GetDeviceInfo payload",e);}
    }

    private void waitReady(long maxMs) throws IOException {
        if(!operations.contains(READY)) return;
        long deadline=SystemClock.elapsedRealtime()+maxMs;
        do {
            try {command(READY);return;}
            catch(PtpError e) {if(e.code!=BUSY) throw e;}
            SystemClock.sleep(150);
        } while(!destroyed && SystemClock.elapsedRealtime()<deadline);
        throw new IOException("Camera still busy");
    }
    private void beginLive() {
        if(!wantLive || !session || destroyed || capturing) return;
        if(!operations.contains(START_LV) || !operations.contains(GET_LV)) {
            log("Camera does not advertise live view"); wantLive=false; return;
        }
        cancelFrame();
        try {
            if(!cameraLive) {
                waitReady(5000);
                command(START_LV); cameraLive=true;
                log("Live view started");
            }
            busyFrames=0; goodFrames=0; decodeFailures=0; fpsFrames=0; fpsSince=SystemClock.elapsedRealtime();
            state(model+" • starting preview");
            scheduleFrame(700);
        } catch(IOException e) {fail(e);}
    }
    private void scheduleFrame(long delay) {
        if(wantLive && cameraLive && session && !destroyed)
            frameJob=io.schedule(this::pollFrame,delay,TimeUnit.MILLISECONDS);
    }
    private void pollFrame() {
        frameJob=null;
        if(!wantLive || !session || !cameraLive || destroyed || capturing) return;
        try {
            byte[] payload;
            try {payload=command(GET_LV);}
            catch(PtpError e) {
                if((e.code==BUSY || e.code==0xa00b) && ++busyFrames<=25) {
                    scheduleFrame(150);return;
                }
                throw e;
            }
            busyFrames=0;
            int j=0;
            while(j+2<payload.length && !(payload[j]==(byte)0xff &&
                payload[j+1]==(byte)0xd8 && payload[j+2]==(byte)0xff)) j++;
            Bitmap bitmap=j+2<payload.length?BitmapFactory.decodeByteArray(payload,j,payload.length-j):null;
            if(bitmap==null) {
                if(++decodeFailures%30==1) log("Preview JPEG not decoded: "+payload.length+" bytes");
                if(decodeFailures>=30) throw new IOException("Too many undecodable live-view frames");
            } else {
                if(goodFrames==0) log("First preview: "+bitmap.getWidth()+" x "+bitmap.getHeight());
                goodFrames++; decodeFailures=0; fpsFrames++;
                if(goodFrames>=30) reconnects=0;
                if(!destroyed && ui!=null) runOnUiThread(() -> ui.frame(bitmap));
            }
            long now=SystemClock.elapsedRealtime();
            if(now-fpsSince>=1000) {
                state(model+" • "+String.format(Locale.US,"%.1f FPS",fpsFrames*1000.0/(now-fpsSince)));
                fpsSince=now; fpsFrames=0;
            }
            scheduleFrame(40);
        } catch(IOException | RuntimeException e) {fail(e);}
    }
    private void endLive() throws IOException {
        cancelFrame();
        if(cameraLive) {command(END_LV);cameraLive=false;log("Live view stopped");}
    }
    private void capture() {
        if(destroyed) return;
        if(!session || !operations.contains(CAPTURE_CARD)) {
            log("Connect first; Nikon SD-card capture must be advertised.");notice("Camera not ready for capture");state("Camera not ready");return;
        }
        capturing=true; cancelFrame(); state("Capturing");
        boolean sent=false, accepted=false;
        try {
            endLive();
            waitReady(6000);
            // Nikon InitiateCaptureRecInMedia: no autofocus, save to SD card.
            // Never repeat a shutter command automatically after a timeout.
            log("Capture: Nikon 9207 / manual focus / SD card");
            sent=true;
            command(CAPTURE_CARD,0xffffffff,0); accepted=true;
            log("Camera accepted capture; waiting for ready");
            waitReady(15000);
            log("Camera ready after capture. Check SD card for the photo.");
            notice("Capture accepted • check SD card");
        } catch(PtpError e) {
            log((accepted?"Post-capture status error: ":"Camera declined capture/action: ")+e.getMessage());
            notice(accepted?"Capture status uncertain • check SD card":"Camera declined capture");
            if(!sent) {
                capturing=false; fail(e);return;
            }
        } catch(IOException | RuntimeException e) {
            if(sent) {log("Capture outcome uncertain; check SD card. Shutter will not be retried.");notice("Capture uncertain • check SD card");}
            capturing=false; fail(e);return;
        } finally {capturing=false;}
        if(wantLive && session) beginLive(); else state(model+" • connected");
    }
    @Override protected void onDestroy() {
        destroyed=true;
        unregisterReceiver(permissionReceiver); unregisterReceiver(deviceReceiver);
        try {io.execute(() -> {cancelRecovery();release(true);});} catch(RejectedExecutionException ignored){}
        io.shutdown();
        super.onDestroy();
    }
}
