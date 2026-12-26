package kr.wol.galaxywin;

import android.app.*;
import android.content.*;
import android.os.*;
import android.net.wifi.WifiManager;
import android.util.Log;
import org.json.JSONObject;

public class GatewayService extends Service implements WifiKeeper.Listener {
    private static final String TAG="WolGateway";
    private volatile boolean stopping;
    static volatile boolean running;
    private Thread worker;
    private WifiKeeper wifiKeeper;
    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;
    /** Used so the Wi-Fi watchdog can wake the poller out of its back-off sleep right away. */
    private final Object pollWait=new Object();
    private static final String CHANNEL="wol_gateway";
    static void start(Context c) {
        Intent i=new Intent(c,GatewayService.class);
        if(Build.VERSION.SDK_INT>=26)c.startForegroundService(i);else c.startService(i);
    }
    @Override public IBinder onBind(Intent i){return null;}
    @Override public int onStartCommand(Intent i,int flags,int id) {
        NotificationManager nm=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
        if(Build.VERSION.SDK_INT>=26)nm.createNotificationChannel(new NotificationChannel(CHANNEL,"WoL gateway",NotificationManager.IMPORTANCE_LOW));
        Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,CHANNEL):new Notification.Builder(this);
        PendingIntent pi=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT>=23?PendingIntent.FLAG_IMMUTABLE:0));
        startForeground(101,b.setSmallIcon(android.R.drawable.ic_menu_share).setContentTitle("Galaxy Win WoL").setContentText("원격 전원 명령 대기 중").setContentIntent(pi).setOngoing(true).build());
        if(!Config.prefs(this).getBoolean("enabled",false)){stopSelf();return START_NOT_STICKY;}
        if(worker!=null)return START_STICKY;
        stopping=false; running=true;
        try {
            acquireLocks();
            worker=new Thread(new Runnable(){public void run(){loop();}},"wol-poller");worker.start();
            if(wifiKeeper==null)wifiKeeper=new WifiKeeper(this,this);
            wifiKeeper.start();
        }catch(Exception e){releaseLocks();Config.status(this,"서비스 시작 실패: "+e.getClass().getSimpleName());Config.prefs(this).edit().putBoolean("enabled",false).apply();stopSelf();}
        return START_STICKY;
    }
    /** CPU partial wake lock keeps the poller/watchdog running in sleep; WifiLock keeps Wi-Fi at full power. */
    private void acquireLocks() {
        PowerManager pm=(PowerManager)getSystemService(POWER_SERVICE);
        if(cpu==null)cpu=pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"GalaxyWinWoL:cpu");
        if(!cpu.isHeld())cpu.acquire();
        try {
            WifiManager wm=(WifiManager)getApplicationContext().getSystemService(WIFI_SERVICE);
            if(wm!=null) {
                if(wifi==null)wifi=wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF,"GalaxyWinWoL:wifi");
                if(wifi!=null && !wifi.isHeld())wifi.acquire();
            }
        } catch(Exception e) {
            // Wi-Fi may enter power save, but polling/CPU wake lock keep working.
            Log.w(TAG,"WifiLock acquire failed: "+e.getClass().getSimpleName());
        }
    }
    private void releaseLocks() {
        try { if(wifi!=null && wifi.isHeld())wifi.release(); } catch(Exception ignored) {}
        try { if(cpu!=null && cpu.isHeld())cpu.release(); } catch(Exception ignored) {}
    }
    /** Wi-Fi came back after an outage: poll the server now instead of waiting out the back-off. */
    @Override public void onWifiReconnected(){ wakePoller(); }
    private void wakePoller(){ synchronized(pollWait){ pollWait.notifyAll(); } }
    private void loop() {
        RemoteClient client=null;
        int delay=5;
        while(!stopping && !Thread.currentThread().isInterrupted()) {
            try {
                Config c=Config.load(this); c.validateRemote(); WolSender.requireWifi(this);
                if(client==null)client=new RemoteClient();
                JSONObject response=client.request(c,"/api/poll",new JSONObject());
                if(stopping || Thread.currentThread().isInterrupted()) break;
                JSONObject command=response.optJSONObject("command");
                if(command==null) {
                    Config.status(this,"서버 연결 정상 · 명령 대기");
                } else {
                    String id=command.getString("id");
                    if(!id.matches("[0-9a-f]{32}"))throw new IllegalArgumentException("명령 ID 오류");
                    String result="sent";
                    // A successful local send is not proof that the PC booted.
                    try {
                        if(!id.equals(Config.prefs(this).getString("lastSentId",""))) {
                            WolSender.send(this,c);
                            Config.prefs(this).edit().putString("lastSentId",id).commit();
                        }
                    } catch(InterruptedException e){throw e;}
                    catch(Exception e){result="failed";}
                    if(stopping || Thread.currentThread().isInterrupted())break;
                    JSONObject ack=new JSONObject().put("id",id).put("result",result);
                    client.request(c,"/api/ack",ack);
                    Config.status(this,result.equals("sent")?"매직 패킷 전송 완료 (부팅 확인 아님)":"매직 패킷 전송 실패");
                }
                delay=5;
            }catch(InterruptedException e){break;}
            catch(Exception e){if(!stopping)Config.status(this,"연결/처리 오류: "+e.getClass().getSimpleName()+(e instanceof java.io.IOException && e.getMessage()!=null?" ("+safeMessage(e)+")":""));delay=Math.min(60,delay*2);}
            try{synchronized(pollWait){pollWait.wait(delay*1000L);}}catch(InterruptedException e){break;}
        }
    }
    private String safeMessage(Exception e) {
        String m=e.getMessage();
        // Avoid leaking URL or credentials through OS logs/UI.
        if(m.startsWith("서버 HTTP ")||m.startsWith("KT 공유기")||m.startsWith("Wi-Fi")||m.startsWith("서버 응답"))return m;
        return "네트워크/TLS 설정 확인";
    }
    @Override public void onDestroy(){
        stopping=true;running=false;
        if(wifiKeeper!=null){wifiKeeper.stop();wifiKeeper=null;}
        Thread t=worker; worker=null;
        if(t!=null)t.interrupt();
        wakePoller();
        releaseLocks();
        stopForeground(true);Config.status(this,"서비스 중지");super.onDestroy();
    }
}
