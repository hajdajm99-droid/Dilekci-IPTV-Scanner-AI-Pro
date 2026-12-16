package com.dilekci.scanner.ai.pro;

import android.app.*;
import android.content.*;
import android.os.*;
import android.media.MediaPlayer;
import android.net.Uri;
import android.view.Surface;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

public class ScanService extends Service {
    public static final String STOP="com.dilekci.scanner.ai.pro.STOP";
    public static final String START="com.dilekci.scanner.ai.pro.START";
    public static volatile String status="Tarama bekleniyor";
    public static volatile boolean running=false;
    public static volatile Surface surface;
    private static volatile ScanService instance;
    private HandlerThread worker;
    private Handler handler;
    private volatile boolean destroyed;
    private volatile String stage="Bekleme";
    private volatile long stageSince=SystemClock.elapsedRealtime();
    private volatile boolean stopRequested;
    private final Handler monitor=new Handler(Looper.getMainLooper());
    private void stage(String value){stageSince=SystemClock.elapsedRealtime();stage=value;}
    private final Runnable watchdog=new Runnable(){public void run(){
        if(destroyed)return;
        long seconds=(SystemClock.elapsedRealtime()-stageSince)/1000;
        if(running && seconds>=65){
            status="V3 teşhis: "+stage+" | "+seconds+" sn | "+(stopRequested?"Durdurma bekliyor":"İşlem yanıt vermiyor");
        }
        monitor.postDelayed(this,1000);
    }};
    private final LinkedHashMap<String,String> queue=new LinkedHashMap<>();
    private final LinkedHashMap<String,String> passed=new LinkedHashMap<>();
    private final Map<String,String> bestUrl=new HashMap<>();
    private final Map<String,Long> bestQuality=new HashMap<>();
    private int duplicates;
    private String channelKey(String name,String url){
        String key=name.toLowerCase(Locale.ROOT).trim().replaceAll("\\s+"," ");
        key=key.replaceAll("(?:[ _-]+(?:uhd|fhd|hd|sd|4k|2160p|1080p|720p|480p))+$", "").trim();
        return key.isEmpty()||key.equals("kanal") ? "url:"+url : "name:"+key;
    }
    private int total;
    private String currentUrl, currentName;
    private MediaPlayer player;
    private int index, token, failed, lowQuality, stalled, timedOut, saveErrors;
    private String counters(){return " | Başarılı: "+passed.size()+" | Hata: "+failed+" | Tekrarlanan: "+duplicates+" | Düşük kalite: "+lowQuality+" | Takılan: "+stalled+" | Zaman aşımı: "+timedOut+" | Kayıt hatası: "+saveErrors;}
    private Uri exportUri;
    private String exportName;
    public static void setPreview(Surface s){
        surface=s;
        ScanService service=instance;
        if(service!=null && service.handler!=null) service.handler.post(()->{
            if(service.player!=null && !service.destroyed)try{Surface latest=surface; service.player.setSurface(latest!=null&&latest.isValid()?latest:null);}catch(Exception ignored){}
        });
    }
    @Override public void onCreate(){super.onCreate();worker=new HandlerThread("DilekciScan", android.os.Process.THREAD_PRIORITY_BACKGROUND);worker.start();handler=new Handler(worker.getLooper());instance=this;monitor.post(watchdog);
        if(Build.VERSION.SDK_INT>=26)getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("scan","Kanal tarama",NotificationManager.IMPORTANCE_LOW));
    }
    private Notification notification(){
        Intent stop=new Intent(this,ScanService.class).setAction(STOP);
        PendingIntent action=PendingIntent.getService(this,1,stop,PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b=Build.VERSION.SDK_INT>=26?new Notification.Builder(this,"scan"):new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("Dilekçi IPTV tarama").setContentText(status).setOngoing(running).addAction(android.R.drawable.ic_media_pause,"Durdur",action).build();
    }
    private void update(String s){status=s;getSystemService(NotificationManager.class).notify(71,notification());}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(intent==null||STOP.equals(intent.getAction())){stopRequested=true;handler.post(()->end("Tarama durduruldu."+counters()));return START_NOT_STICKY;}
        if(!START.equals(intent.getAction()))return START_NOT_STICKY;
        if(running)return START_NOT_STICKY;
        stopRequested=false;stage("Liste hazırlama");running=true;status="Liste hazırlanıyor";startForeground(71,notification());
        handler.post(this::begin);return START_NOT_STICKY;
    }
    private void begin(){
        if(destroyed||!running)return;
        release();token++;
        queue.clear();passed.clear();bestUrl.clear();bestQuality.clear();index=0;duplicates=0;failed=lowQuality=stalled=timedOut=saveErrors=0;exportUri=null;exportName="DILEKCI_BASARILI_"+System.currentTimeMillis()+".m3u";
        try(BufferedReader r=new BufferedReader(new InputStreamReader(openFileInput("scan_queue.m3u"),StandardCharsets.UTF_8))){String line,name="Kanal";while((line=r.readLine())!=null){if(line.startsWith("#EXTINF:")){int c=line.indexOf(',');name=c>=0?line.substring(c+1):"Kanal";}else if(line.startsWith("https://")||line.startsWith("http://")){queue.putIfAbsent(line,name);name="Kanal";}}}catch(Exception e){end("Liste okunamadı");return;}
        total=queue.size();next();
    }
    private void next(){
        release();
        if(!running||destroyed)return;
        if(index>=total){end("Bitti: "+index+"/"+total+counters());return;}
        Iterator<Map.Entry<String,String>> pending=queue.entrySet().iterator();
        Map.Entry<String,String> entry=pending.next();
        currentUrl=entry.getKey();currentName=entry.getValue();pending.remove();
        final int t=++token;String url=currentUrl;update("Test: "+currentName+" | "+(index+1)+"/"+total+counters());
        try{stage("MediaPlayer oluşturma");player=new MediaPlayer();stage("setDataSource");player.setDataSource(this,Uri.parse(url));stage("Oynatıcı ayarları");player.setVolume(0,0);player.setWakeMode(this,PowerManager.PARTIAL_WAKE_LOCK);Surface preview=surface;if(preview!=null&&preview.isValid())player.setSurface(preview);
            player.setOnErrorListener((p,w,e)->{finish(t,false);return true;});player.setOnCompletionListener(p->finish(t,false));
            player.setOnPreparedListener(p->{if(t!=token)return;try{stage("start");p.start();sample(t,0,-1,0);}catch(Exception e){finish(t,false);}});
            stage("prepareAsync");player.prepareAsync();stage("Hazırlanma bekleniyor");handler.postDelayed(()->{if(t==token&&running){timedOut++;finish(t,false);}},60000);
        }catch(Exception e){finish(t,false);}
    }
    private void sample(int t,int count,int last,int misses){
        handler.postDelayed(()->{
            if(t!=token||!running||player==null)return;
            try{
                stage("getCurrentPosition");int pos=player.getCurrentPosition();
                stage("isPlaying");boolean moving=player.isPlaying()&&(last<0||pos>last);
                int bad=moving?0:misses+1;
                if(bad>=3){stalled++;finish(t,false);return;}
                stage("getVideoHeight");int height=player.getVideoHeight();
                if(count>=3&&height>0&&height<720){lowQuality++;finish(t,false);return;}
                if(count>=14&&moving&&height>=720){finish(t,true);return;}
                sample(t,moving?count+1:0,pos,bad);
            }catch(Exception e){finish(t,false);}
        },2000);
    }
    private void finish(int t,boolean ok){
        if(t!=token||!running)return;
        token++;
        if(ok){
            String u=currentUrl, name=currentName, key=channelKey(name,u);
            stage("Kalite ölçümü");long quality=(long)player.getVideoHeight()*100000L+player.getVideoWidth();
            String previous=bestUrl.get(key);
            if(previous!=null){duplicates++;failed++;}
            if(previous==null||quality>bestQuality.get(key)){
                if(previous!=null)passed.remove(previous);
                passed.put(u,name);bestUrl.put(key,u);bestQuality.put(key,quality);
                release();
                try{stage("M3U kayıt");save();}catch(Exception e){saveErrors++;}
            }
        }
        else failed++;
        release();currentUrl=null;currentName=null;index++;handler.postDelayed(this::next,250);
    }
    private void save()throws IOException{
        if(Build.VERSION.SDK_INT>=29){if(exportUri==null){ContentValues v=new ContentValues();v.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,exportName);v.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"audio/x-mpegurl");v.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS);exportUri=getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,v);}if(exportUri==null)throw new IOException();try(OutputStream o=getContentResolver().openOutputStream(exportUri,"wt")){if(o==null)throw new IOException();writePassed(o);}}
        else try(FileOutputStream o=openFileOutput(exportName,MODE_PRIVATE)){writePassed(o);}
    }
    private void writePassed(OutputStream stream)throws IOException{
        BufferedWriter writer=new BufferedWriter(new OutputStreamWriter(stream,StandardCharsets.UTF_8));
        writer.write("#EXTM3U\n");
        for(Map.Entry<String,String> e:passed.entrySet()){
            writer.write("#EXTINF:-1,");writer.write(e.getValue().replace('\n',' ').replace('\r',' '));writer.write('\n');writer.write(e.getKey());writer.write('\n');
        }
        writer.flush();
    }
    private void release(){if(player!=null){MediaPlayer old=player;player=null;stage("Dinleyicileri kaldırma");try{old.setOnPreparedListener(null);old.setOnErrorListener(null);old.setOnCompletionListener(null);}catch(Exception ignored){}try{stage("release");old.release();stage("Oynatıcı kapandı");}catch(Exception ignored){}}}
    private void end(String s){running=false;token++;handler.removeCallbacksAndMessages(null);release();queue.clear();passed.clear();bestUrl.clear();bestQuality.clear();currentUrl=null;currentName=null;status=s;stopForeground(true);stopSelf();}
    @Override public void onDestroy(){
        destroyed=true;monitor.removeCallbacks(watchdog);running=false;if(instance==this)instance=null;
        handler.post(()->{token++;handler.removeCallbacksAndMessages(null);release();queue.clear();passed.clear();bestUrl.clear();bestQuality.clear();currentUrl=null;currentName=null;worker.quitSafely();});
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent i){return null;}
}
