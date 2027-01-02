package com.dilekci.scanner.ai.pro;

import android.app.*;
import android.database.Cursor;
import android.content.*;
import android.os.*;
import android.net.Uri;
import android.view.Surface;
import java.util.*;
import java.io.*;
import java.nio.charset.StandardCharsets;

public class ScanService extends Service {
    public static final String STOP="com.dilekci.scanner.ai.pro.STOP";
    public static final String CANCEL="com.dilekci.scanner.ai.pro.CANCEL";
    public static final String START="com.dilekci.scanner.ai.pro.START";
    public static volatile String status="Tarama bekleniyor";
    public static volatile boolean running=false;
    public static volatile Surface surface;
    private static volatile ScanService instance;
    public static final Object QUEUE_LOCK=new Object();
    // Prevent finishing a job while an approved batch is being prepared in this process.
    public static int queueBuilders=0; // Access only under QUEUE_LOCK.
    private static File[] batchFiles(Context context,String prefix){
        File[] files=context.getFilesDir().listFiles((dir,name)->name.startsWith(prefix)&&name.endsWith(".m3u"));
        if(files==null)return new File[0];
        Arrays.sort(files,Comparator.comparing(File::getName));return files;
    }
    public static File[] waitingFiles(Context context){return batchFiles(context,"scan_wait_");}
    public static File[] freshFiles(Context context){return batchFiles(context,"scan_new_");}
    private void hold(File file)throws IOException{
        File target=new File(getFilesDir(),"scan_held_"+UUID.randomUUID()+"_"+file.getName());
        if(!file.renameTo(target))throw new IOException("Eski kuyruk arşivlenemedi.");
    }
    private void holdOtherBatches(File keep)throws IOException{
        for(File file:waitingFiles(this)){
            if(store.wasReceived(file))consumeWaiting(file);else hold(file);
        }
        for(File file:freshFiles(this)){
            if(file.equals(keep))continue;
            if(store.wasReceived(file))consumeWaiting(file);else hold(file);
        }
    }
    private File pendingFresh(){
        File latest=null;
        for(File file:freshFiles(this)){
            if(store.wasReceived(file))consumeWaiting(file);else latest=file;
        }
        return latest;
    }
    private void resetPlayback(){
        token++;inFlight=false;
        handler.removeCallbacksAndMessages(null);
        if(remote!=null)try{remote.send(Message.obtain(null,PlayerService.STOP));}catch(Exception ignored){}
        disconnect();
    }
    private void cancelOldQueue(int requestId){
        // A delayed cancel must never cancel a subsequently requested new scan.
        if(destroyed)return;
        try{
            synchronized(QUEUE_LOCK){
                if(requestId!=handledStartId||requestId!=latestRequestedStartId)return;
                if(queueBuilders>0){handler.postDelayed(()->cancelOldQueue(requestId),500);return;}
                resetPlayback();
                if(store==null)store=new ScanStore(this);
                holdOtherBatches(null);
                store.cancelQueue();
            }
            dirty=false;dirtyCount=0;
            end("Eski kuyruk iptal edildi; SQLite sonuçları arşivlendi.",false);
        }catch(Exception e){end("Kuyruk iptal edilemedi; kayıtlar korundu.",false);}
    }
    private void consumeWaiting(File file){
        // An atomic receipt already exists; a filesystem cleanup failure must not replay a batch.
        if(!file.delete()&&file.exists())android.util.Log.w("DilekciScan","Processed batch cleanup deferred");
    }
    private boolean hasWaitingWork(){
        for(File file:waitingFiles(this)){
            if(store.wasReceived(file)){consumeWaiting(file);continue;}
            return true;
        }
        return false;
    }
    private void appendWaiting()throws IOException{
        if(index>=total)return; // A fully tested job must never take a new batch.
        for(File file:waitingFiles(this)){
            if(store.wasReceived(file)){consumeWaiting(file);continue;}
            int added=store.appendQueue(file);
            if(added<0)return; // Finish this job first; keep overflow batch intact.
            consumeWaiting(file);total+=added;
        }
    }
    private HandlerThread worker;
    private Handler handler, commands;
    private int handledStartId;
    private int latestRequestedStartId; // Access under QUEUE_LOCK.
    private volatile boolean destroyed;
    private Messenger remote;
    private ServiceConnection connection;
    private boolean inFlight;
    private int recoveries, connectionFailures, consecutiveErrors;
    private String lastDetail="", lastSaveError="";
    private boolean checkingRecovery;
    private int retryCount, dirtyCount, systemRetries;
    private long lastSavedAt, nextExportAttemptAt;
    private int exportFailureStreak;
    private boolean dirty;
    private final Runnable deadline = () -> recover("Oynatıcı zaman aşımı");
    private final Runnable nextTask = this::next;
    private final Runnable connectTask = this::connect;
    private Messenger replies;
    // Diagnostic state stays on the existing scan worker; never changes test outcomes.
    private long diagnosticStartedAt, diagnosticPhaseAt, diagnosticLongestMs;
    private String diagnosticPhase="", diagnosticPrevious="", diagnosticLongestPhase="", diagnosticLastActivePhase="";
    private String diagnosis(){
        if(diagnosticStartedAt==0)return "";
        long elapsed=Math.max(0,diagnosticPhaseAt-diagnosticStartedAt)/1000;
        return " | Teşhis: "+diagnosticPhase+" (başlangıç +"+elapsed+" sn)"
                +(diagnosticPrevious.isEmpty()?"":" | Önceki: "+diagnosticPrevious);
    }
    private void startDiagnosis(){
        diagnosticStartedAt=diagnosticPhaseAt=SystemClock.elapsedRealtime();
        diagnosticLongestMs=0;diagnosticLongestPhase="";
        diagnosticPhase="Oynatıcıya istek gönderiliyor";
        diagnosticLastActivePhase=diagnosticPhase;
    }
    private void recordDiagnosticPhase(long now){
        if(diagnosticStartedAt==0)return;
        long duration=Math.max(0,now-diagnosticPhaseAt);
        if(duration>=diagnosticLongestMs){
            diagnosticLongestMs=duration;diagnosticLongestPhase=diagnosticPhase;
        }
        android.util.Log.d("DilekciScan","Teşhis | "+diagnosticPhase+" | "+duration+" ms");
    }
    private void changeDiagnosis(String phase){
        if(diagnosticStartedAt==0)return;
        long now=SystemClock.elapsedRealtime();
        recordDiagnosticPhase(now);
        diagnosticPhase=phase;diagnosticPhaseAt=now;
        // The player reports cleanup immediately before RESULT. Preserve the actual test phase.
        if(!"Test bitti / oynatıcı kapatılıyor".equals(phase))diagnosticLastActivePhase=phase;
    }
    private void closeDiagnosis(String state){
        if(diagnosticStartedAt==0)return;
        long now=SystemClock.elapsedRealtime();
        recordDiagnosticPhase(now);
        long elapsed=Math.max(0,now-diagnosticStartedAt)/1000;
        diagnosticPrevious=state+" / "+elapsed+" sn; en uzun: "+diagnosticLongestPhase
                +" "+(diagnosticLongestMs/1000)+" sn";
        diagnosticStartedAt=0;diagnosticPhaseAt=0;diagnosticPhase="";
    }

    // Diagnostic labels indicate the observed phase, not an inferred network cause.
    private String detailedOutcome(String result,String detail){
        String original=(detail==null||detail.trim().isEmpty())?"Oynatıcı ayrıntılı neden bildirmedi":detail;
        if(diagnosticStartedAt==0||diagnosticLastActivePhase.isEmpty())return original;
        String phase=diagnosticLastActivePhase;
        if("timeout".equals(result)){
            if("Bağlantı ve hazırlık".equals(phase))
                return "Zaman aşımı: bağlantı/hazırlık tamamlanmadı; kesin neden bilinmiyor | "+original;
            if("İlk görüntü bekleniyor".equals(phase))
                return "Zaman aşımı: hazırlık sonrası ilk görüntü oluşmadı | "+original;
            return "Zaman aşımı aşaması: "+phase+" | "+original;
        }
        return original+" | Son test aşaması: "+phase;
    }

    private void connect(){
        if(!running || destroyed || connection!=null)return;
        ServiceConnection c=new ServiceConnection(){
            public void onServiceConnected(ComponentName n, IBinder binder){
                handler.post(()->{if(connection!=this || !running)return;
                    handler.removeCallbacks(deadline); remote=new Messenger(binder);
                    connectionFailures=0; if(currentUrl!=null) playCurrent(); else next();});
            }
            public void onServiceDisconnected(ComponentName n){handler.post(()->{if(connection==this)recover("Oynatıcı yeniden başlatılıyor");});}
            public void onBindingDied(ComponentName n){onServiceDisconnected(n);}
            public void onNullBinding(ComponentName n){onServiceDisconnected(n);}
        };
        connection=c;
        try{if(!bindService(new Intent(this,PlayerService.class),c,Context.BIND_AUTO_CREATE)){connection=null;recover("Bağlantı kurulamadı");return;}}
        catch(Exception e){connection=null;recover("Bağlantı kurulamadı");return;}
        handler.postDelayed(deadline,15000);
    }
    private void disconnect(){
        handler.removeCallbacks(deadline);
        ServiceConnection c=connection;connection=null;remote=null;
        if(c!=null)try{unbindService(c);}catch(Exception ignored){}
    }
    // A broken verification environment must never consume pending channels.
    private void pauseForSystem(String reason){
        end("Tarama güvenli şekilde duraklatıldı: "+reason
            +" | Bekleyen kanal sonuçlandırılmadı. Önizlemeyi kontrol edin; Bekleyene devam et ile sürdürün."
            +" | "+index+"/"+total+counters());
    }
    private void recover(String reason){
        if(!running||destroyed)return;
        boolean had=inFlight;
        String recoveryDiagnosis=had?diagnosis():"";
        if(had)closeDiagnosis("Kurtarma: "+diagnosticPhase);
        inFlight=false;token++;
        // Discard only obsolete playback work; preserve separately queued user actions.
        handler.removeCallbacks(nextTask);
        handler.removeCallbacks(connectTask);
        handler.removeCallbacks(deadline);
        // Stop the previous request before disconnecting; late replies are invalidated.
        if(remote!=null)try{remote.send(Message.obtain(null,PlayerService.STOP));}catch(Exception ignored){}
        disconnect();
        if(had){
            recoveries++;checkingRecovery=true;consecutiveErrors=0;
            if(++systemRetries>2){
                // Leave this row pending. A failed player must not advance the queue.
                pauseForSystem("Oynatıcı üç denemede toparlanamadı: "+reason);
                return;
            }
        }else if(++connectionFailures>=3){pauseForSystem("Oynatıcı bağlantısı kurulamadı.");return;}
        update(reason+" | "+index+"/"+total+counters()+recoveryDiagnosis);
        handler.postDelayed(connectTask,1500);
    }
    private boolean receive(Message msg){
        if(msg.what==PlayerService.PHASE){
            if(running&&inFlight&&msg.arg1==token){
                changeDiagnosis(msg.getData().getString("phase","Oynatıcı"));
                // Only the existing UI status is updated. No extra notification or DB writes.
                status="Test: "+currentName+" | "+(index+1)+"/"+total+counters()+diagnosis();
            }
            return true;
        }
        if(msg.what!=PlayerService.RESULT)return false;
        if(!running||!inFlight||msg.arg1!=token)return true;
        Bundle data=msg.getData();String result=data.getString("result", "error");
        lastDetail=data.getString("detail", "");
        if(result.startsWith("SYSTEM") || lastDetail.startsWith("SYSTEM:")){recover("Sistem hatası; kanal yeniden denenecek: "+lastDetail);return true;}
        if("unverified".equals(result)&&(lastDetail.startsWith("Doğrulama: önizleme yüzeyi")
                ||lastDetail.startsWith("Doğrulama beklemede:"))){
            pauseForSystem(lastDetail);return true;
        }
        Surface p=surface;
        if(p==null||!p.isValid()){pauseForSystem("Sonuç alınırken önizleme yüzeyi kullanılamıyor.");return true;}
        if("error".equals(result)) consecutiveErrors++; else consecutiveErrors=0;
        if("strict_ok".equals(result) && data.getInt("height")>=720 && data.getInt("width")>0) checkingRecovery=false;
        if("strict_ok".equals(result) && (data.getInt("height")<720 || data.getInt("width")<=0)){
            result="unverified";lastDetail="Doğrulama: sonuç görüntü boyutu geçersiz";
        }
        finish(result,data.getInt("width"),data.getInt("height"),lastDetail);return true;
    }
    private ScanStore store;
    private long currentId;
    private void closeStore(){if(store!=null){store.close();store=null;}}
    private final LinkedHashMap<String,String> passed=new LinkedHashMap<>();
    private final Map<String,String> bestUrl=new HashMap<>();
    private final Map<String,Long> bestQuality=new HashMap<>();
    private int strictPassed, duplicates, systemDeferred, legacyPassed, unverified, otherResults;
    // Compile channel identity patterns once instead of once per result.
    private static final java.util.regex.Pattern CHANNEL_SPACE=java.util.regex.Pattern.compile("\\s+");
    private static final java.util.regex.Pattern CHANNEL_QUALITY=java.util.regex.Pattern.compile("(?:[ _-]+(?:uhd|fhd|hd|sd|4k|2160p|1080p|720p|480p))+$");
    private String channelKey(String name,String url,String country){
        String key=CHANNEL_SPACE.matcher(name.toLowerCase(Locale.ROOT).trim()).replaceAll(" ");
        key=CHANNEL_QUALITY.matcher(key).replaceAll("").trim();
        if(key.isEmpty()||key.equals("kanal"))return "url:"+url;
        // Distinct explicitly recorded countries are distinct channel identities.
        // Preserve the former name grouping when no country metadata exists.
        String scope=country==null?"":country.trim().toUpperCase(Locale.ROOT);
        return scope.isEmpty()?"name:"+key:"country:"+scope.length()+":"+scope+":"+key;
    }
    private int total;
    private String currentUrl, currentName, currentCountry;
    private int index, token, playbackErrors, lowQuality, stalled, timedOut, saveErrors;
    private String counters(){
        return " | Sıkı test (ham): "+strictPassed+" | Benzersiz başarılı: "+passed.size()
            +" | Tekrarlanan: "+duplicates+" | Eski test: "+legacyPassed
            +" | Doğrulanamadı: "+unverified+" | Açılmayan / hata: "+playbackErrors
            +" | Düşük kalite: "+lowQuality+" | Takılan: "+stalled+" | Zaman aşımı: "+timedOut
            +" | Sistem hatası: "+systemDeferred+" | Diğer: "+otherResults
            +" | Kayıt hatası: "+saveErrors+" | Kurtarma: "+recoveries
            +(lastDetail.isEmpty()?"":" | Oynatıcı: "+lastDetail)
            +(lastSaveError.isEmpty()?"":" | Kayıt: "+lastSaveError);
    }
    private Uri exportUri;
    private String exportName;
    private boolean exportPublished, exportRecreated, mergedFinalOnly;
    public static void setPreview(Surface s){
        surface=s;ScanService service=instance;
        if(service!=null&&service.handler!=null)service.handler.post(service::sendPreview);
    }
    private void sendPreview(){
        if(remote==null||!inFlight||!running)return;
        Message m=Message.obtain(null,PlayerService.PREVIEW);m.arg1=token;Bundle b=new Bundle();
        Surface p=surface;
        if(p==null||!p.isValid()){pauseForSystem("Önizleme yüzeyi kullanılamıyor.");return;}
        b.putParcelable("surface",p);m.setData(b);
        try{remote.send(m);}catch(Exception e){recover("Önizleme bağlantısı kesildi");}
    }
    @Override public void onCreate(){super.onCreate();worker=new HandlerThread("DilekciScan",android.os.Process.THREAD_PRIORITY_BACKGROUND);worker.start();handler=new Handler(worker.getLooper());commands=new Handler(worker.getLooper());replies=new Messenger(new Handler(worker.getLooper(),this::receive));instance=this;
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
        final String action=intent==null?STOP:intent.getAction();
        if(!START.equals(action)&&!STOP.equals(action)&&!CANCEL.equals(action))return START_NOT_STICKY;
        synchronized(QUEUE_LOCK){
            latestRequestedStartId=id;
            if(START.equals(action))startForeground(71,notification());
            // Serialize commands separately from playback callbacks. end() must not erase a newer START.
            commands.post(()->{
                if(destroyed)return;
                handledStartId=id;
                if(STOP.equals(action)){end("Tarama durduruldu."+counters());return;}
                if(CANCEL.equals(action)){cancelOldQueue(id);return;}
                if(running&&store!=null){
                    try{
                        if(pendingFresh()!=null){
                            resetPlayback();flushResults(true);begin();return;
                        }
                        appendWaiting();
                        update("Kuyruk güncellendi | "+index+"/"+total+counters());
                    }catch(Exception e){end("Bekleyen kuyruk işlenemedi; kayıtlar korundu."+counters());}
                    return;
                }
                running=true;update("Liste hazırlanıyor");begin();
            });
        }
        return START_NOT_STICKY;
    }
    private void begin(){
        if(destroyed||!running)return;
        diagnosticStartedAt=diagnosticPhaseAt=0;diagnosticPhase=diagnosticPrevious=diagnosticLastActivePhase="";
        token++;disconnect();inFlight=false;recoveries=connectionFailures=consecutiveErrors=0;checkingRecovery=false;lastDetail=lastSaveError="";
        closeStore();passed.clear();bestUrl.clear();bestQuality.clear();retryCount=dirtyCount=systemRetries=0;currentUrl=currentName=currentCountry=null;dirty=false;lastSavedAt=SystemClock.elapsedRealtime();nextExportAttemptAt=0;exportFailureStreak=0;index=total=0;strictPassed=duplicates=systemDeferred=legacyPassed=unverified=otherResults=0;playbackErrors=lowQuality=stalled=timedOut=saveErrors=0;exportUri=null;exportPublished=false;exportRecreated=false;mergedFinalOnly=false;exportName="DILEKCI_BASARILI_SIKI_"+System.currentTimeMillis()+".m3u";
        try {
            store=new ScanStore(this);
            synchronized(QUEUE_LOCK){
                File fresh=pendingFresh();
                if(fresh!=null){
                    holdOtherBatches(fresh);
                    store.startFreshQueue(fresh);
                    consumeWaiting(fresh);
                }
            }
            if(!store.hasPending()){
                boolean started=false;
                for(File file:waitingFiles(this)){
                    if(store.wasReceived(file)){consumeWaiting(file);continue;}
                    int count=store.replaceQueue(file);
                    consumeWaiting(file);
                    if(count>0){started=true;break;}
                }
                if(!started){end("Bekleyen yeni tarama yok.",false);return;}
            }
            try(Cursor c=store.progress()){
                if(!c.moveToFirst()) throw new IOException("Tarama kaydı yok");
                total=c.getInt(0);index=c.getInt(1);
            }
            try(Cursor c=store.mergeOutput()){
                if(c.moveToFirst()){
                    mergedFinalOnly=true;exportName=c.getString(0);
                    String oldUri=c.getString(1);
                    exportUri=oldUri==null?null:Uri.parse(oldUri);
                    exportPublished=c.getInt(2)!=0;
                }
            }
            try(Cursor c=store.results()){
                while(c.moveToNext()) recordResult(c.getString(3),c.getInt(4),c.getInt(5),c.getString(1),c.getString(2),c.getString(c.getColumnIndexOrThrow("country")));
            }
            if(!passed.isEmpty()){dirty=true;dirtyCount=passed.size();}
            if(index>=total){completeJob();return;}
            appendWaiting();
            connect();
        }catch(Exception e){end("SQLite hatası: "+e.getClass().getSimpleName());}

    }
    private void next(){
        if(!running||destroyed||inFlight)return;
        if(index>=total){completeJob();return;}
        if(remote==null){connect();return;}
        if(currentUrl!=null){playCurrent();return;}
        try(Cursor c=store.nextChannel()){
            if(!c.moveToFirst()){end("Bekleyen kanal bulunamadı."+counters());return;}
            currentId=c.getLong(0);currentUrl=c.getString(1);currentName=c.getString(2);currentCountry=c.getString(c.getColumnIndexOrThrow("country"));
        }catch(Exception e){end("SQLite okuma hatası."+counters());return;}
        retryCount=systemRetries=0;playCurrent();
    }
    private void playCurrent(){
        if(!running||destroyed||inFlight||remote==null||currentUrl==null)return;
        Surface p=surface;
        if(p==null||!p.isValid()){pauseForSystem("Önizleme yüzeyi kullanılamıyor.");return;}
        inFlight=true;int t=++token;
        lastDetail=""; // Do not display the previous channel's error as the current one.
        startDiagnosis();
        update("Test: "+currentName+" | "+(index+1)+"/"+total+counters()+diagnosis());
        Message m=Message.obtain(null,PlayerService.PLAY);m.arg1=t;m.replyTo=replies;
        Bundle b=new Bundle();b.putString("url",currentUrl);b.putParcelable("surface",p);m.setData(b);
        handler.removeCallbacks(deadline);handler.postDelayed(deadline,120000);
        try{remote.send(m);}catch(Exception e){recover("Oynatıcı bağlantısı kesildi");}
    }
    private void finish(String result,int width,int height,String detail){
        boolean failure=!"strict_ok".equals(result)&&!"ok".equals(result);
        String outcomeDetail=failure?detailedOutcome(result,detail):"";
        lastDetail=outcomeDetail;
        closeDiagnosis(result);
        handler.removeCallbacks(deadline);inFlight=false;token++;
        // Persist only this attempt's diagnostic detail, atomically with its result.
        // The player supplies fixed diagnostic text, not URLs or credentials.
        String savedDetail=null;
        if(failure){
            savedDetail=outcomeDetail;
            if(!diagnosticPrevious.isEmpty())savedDetail+=" | "+diagnosticPrevious;
        }
        try{store.complete(currentId,result,width,height,savedDetail);}catch(Exception e){end("SQLite kayıt hatası; kanal beklemede."+counters());return;}
        recordResult(result,width,height,currentUrl,currentName,currentCountry);
        maybeFlushResults();
        currentUrl=null;currentName=null;currentCountry=null;index++;
        if(consecutiveErrors>=3){consecutiveErrors=0;recoveries++;disconnect();handler.postDelayed(connectTask,1500);return;}
        handler.postDelayed(nextTask,2500);
    }
    private void recordResult(String result,int width,int height,String u,String name,String country){
        if("system_deferred".equals(result)){systemDeferred++;return;}
        if("ok".equals(result)&&height>=720){legacyPassed++;return;}
        if("unverified".equals(result)||("strict_ok".equals(result)&&(height<720||width<=0))){unverified++;return;}
        if("strict_ok".equals(result)&&height>=720&&width>0){
            strictPassed++;
            String key=channelKey(name,u,country);long quality=(long)height*100000L+width;
            String previous=bestUrl.get(key);
            if(previous!=null)duplicates++;
            if(previous==null||quality>bestQuality.get(key)){
                if(previous!=null)passed.remove(previous);
                passed.put(u,name);bestUrl.put(key,u);bestQuality.put(key,quality);
                dirty=true;dirtyCount++;


            }
        }else if("low".equals(result)||"ok".equals(result))lowQuality++;
        else if("stalled".equals(result))stalled++;
        else if("timeout".equals(result))timedOut++;
        else if("error".equals(result))playbackErrors++;
        else otherResults++;
    }
    private void maybeFlushResults(){
        if(mergedFinalOnly||!dirty)return;
        long now=SystemClock.elapsedRealtime();
        if(now<nextExportAttemptAt)return;
        // SQLite is committed for every channel; only the full M3U snapshot is batched.
        int count=passed.size();
        int batch=count>=20000?250:count>=5000?100:25;
        long interval=count>=20000?180000L:count>=5000?120000L:60000L;
        if(dirtyCount>=batch||now-lastSavedAt>=interval)flushResults(false);
    }
    private void completeJob(){
        synchronized(QUEUE_LOCK){if(queueBuilders>0){handler.postDelayed(this::completeJob,500);return;}}
        if(index<total){next();return;}
        dirty=!passed.isEmpty();
        flushResults(true);
        if(dirty){
            end("Tarama tamamlandı: "+index+"/"+total+" | M3U kaydı bekliyor."+counters(),false);
            return;
        }
        synchronized(QUEUE_LOCK){
            if(queueBuilders>0){handler.postDelayed(this::completeJob,500);return;}
            try{store.markExported();}catch(Exception e){end("SQLite dışa aktarma işareti kaydedilemedi."+counters(),false);return;}
            if(pendingFresh()!=null||hasWaitingWork()){
                // A completed job stays closed; the next waiting batch starts a fresh job.
                handler.post(this::begin);return;
            }
            end("Bitti: "+index+"/"+total+(passed.isEmpty()?" | Sıkı test geçen kayıt yok; M3U oluşturulmadı.":mergedFinalOnly?" | Tek sonuç M3U: "+exportName:"")+counters(),false);
        }
    }
    private void flushResults(boolean force){
        if(!dirty||(mergedFinalOnly&&index<total))return;
        if(!force&&SystemClock.elapsedRealtime()<nextExportAttemptAt)return;
        try{
            save();dirty=false;dirtyCount=0;lastSavedAt=SystemClock.elapsedRealtime();
            lastSaveError="";exportFailureStreak=0;nextExportAttemptAt=0;
        }catch(Exception e){
            saveErrors++;lastSaveError=e.getClass().getSimpleName();
            exportFailureStreak=Math.min(3,exportFailureStreak+1);
            // Avoid retrying a failed external file write after every channel.
            nextExportAttemptAt=SystemClock.elapsedRealtime()+(30000L<<(exportFailureStreak-1));
        }
    }
    private void save()throws IOException{
        if(Build.VERSION.SDK_INT>=29){
            if(mergedFinalOnly){saveMergedToDownloads();return;}
            try{saveToDownloads();}
            catch(FileNotFoundException e){
                // If a previously visible export vanished, recover once without deleting any files.
                if(exportRecreated||exportUri==null)throw e;
                if(!exportPublished){
                    try {getContentResolver().delete(exportUri,null,null);}catch(Exception ignored){}
                }
                exportRecreated=true;exportPublished=false;exportUri=null;
                exportName="DILEKCI_BASARILI_SIKI_KURTARMA_"+System.currentTimeMillis()+".m3u";
                saveToDownloads();
            }
        }else{
            // Keep legacy private export atomic; write failure must not replace the prior copy.
            android.util.AtomicFile target=new android.util.AtomicFile(new File(getFilesDir(),exportName));
            FileOutputStream out=null;
            try{out=target.startWrite();writePassed(out);target.finishWrite(out);out=null;}
            catch(IOException|RuntimeException e){if(out!=null)target.failWrite(out);throw e;}
        }
    }
    /** A merge job has one durable output identity, including across process restarts. */
    private void saveMergedToDownloads()throws IOException{
        ContentResolver resolver=getContentResolver();
        if(exportUri==null){
            Uri collection=android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
            // Recover a row created just before a process interruption, rather than creating a duplicate.
            Uri includePending=android.provider.MediaStore.setIncludePending(collection);
            try(Cursor found=resolver.query(includePending,new String[]{android.provider.MediaStore.MediaColumns._ID},
                    android.provider.MediaStore.MediaColumns.DISPLAY_NAME+"=? AND "+android.provider.MediaStore.MediaColumns.RELATIVE_PATH+"=?",
                    new String[]{exportName,Environment.DIRECTORY_DOWNLOADS+"/"},null)){
                if(found==null)throw new IOException("Sonuç dosyası sorgulanamadı");
                if(found.moveToFirst()){
                    exportUri=ContentUris.withAppendedId(collection,found.getLong(0));
                    if(found.moveToNext()){exportUri=null;throw new IOException("Birden çok aynı sonuç kaydı bulundu");}
                }
            }
            if(exportUri==null){
                ContentValues values=new ContentValues();
                values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,exportName);
                values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"audio/x-mpegurl");
                values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS+"/");
                values.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
                exportUri=resolver.insert(collection,values);
                if(exportUri==null)throw new IOException("Sonuç dosyası oluşturulamadı");
            }
        }
        // Persist before touching the stream. If a known output is inaccessible, report and retry
        // that same output; never create another file with a new name.
        store.rememberMergeOutput(exportUri.toString(),exportPublished);
        OutputStream opened=resolver.openOutputStream(exportUri,"wt");
        if(opened==null)throw new IOException("Sonuç dosyası açılamadı");
        try(OutputStream out=opened){writePassed(out);}
        if(!exportPublished){
            ContentValues ready=new ContentValues();
            ready.put(android.provider.MediaStore.MediaColumns.IS_PENDING,0);
            if(resolver.update(exportUri,ready,null,null)!=1)throw new IOException("Sonuç yayımlanamadı");
            exportPublished=true;
        }
        store.rememberMergeOutput(exportUri.toString(),true);
    }
    private void saveToDownloads()throws IOException{
        ContentResolver resolver=getContentResolver();
        if(exportUri==null){
            ContentValues values=new ContentValues();
            values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,exportName);
            values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"audio/x-mpegurl");
            values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS);
            values.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
            Uri collection=android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
            exportUri=resolver.insert(collection,values);
            if(exportUri==null)throw new IOException("MediaStore insert failed");
        }
        OutputStream opened;
        try{opened=resolver.openOutputStream(exportUri,"wt");}
        catch(FileNotFoundException first){opened=resolver.openOutputStream(exportUri,"rwt");}
        if(opened==null)throw new IOException("MediaStore stream unavailable");
        try(OutputStream out=opened){writePassed(out);}
        if(!exportPublished){
            ContentValues ready=new ContentValues();
            ready.put(android.provider.MediaStore.MediaColumns.IS_PENDING,0);
            if(resolver.update(exportUri,ready,null,null)!=1)throw new IOException("MediaStore publish failed");
            exportPublished=true;
        }
    }
    private void writePassed(OutputStream stream)throws IOException{
        BufferedWriter writer=new BufferedWriter(new OutputStreamWriter(stream,StandardCharsets.UTF_8),32768);
        writer.write("#EXTM3U\n");
        Map<String,String[]> metadata=new HashMap<>();
        try(Cursor c=store.results()){
            int country=c.getColumnIndexOrThrow("country");
            int category=c.getColumnIndexOrThrow("category");
            while(c.moveToNext()){
                String url=c.getString(1);
                if(passed.containsKey(url))
                    metadata.put(url,new String[]{c.getString(country),c.getString(category)});
            }
        }
        for(Map.Entry<String,String> e:passed.entrySet()){
            writer.write("#EXTINF:-1");
            String[] fields=metadata.get(e.getKey());
            if(fields!=null){
                writeMetadata(writer,"tvg-country",fields[0]);
                writeMetadata(writer,"group-title",fields[1]);
            }
            writer.write(',');writer.write(e.getValue().replace('\n',' ').replace('\r',' '));writer.write('\n');writer.write(e.getKey());writer.write('\n');
        }
        writer.flush();
    }
    private static void writeMetadata(BufferedWriter writer,String key,String value)throws IOException{
        if(value==null||value.trim().isEmpty())return;
        String clean=value.replace('\r',' ').replace('\n',' ').replace('"','\'').trim();
        writer.write(" "+key+"=\""+clean+"\"");
    }

    private void end(String s){end(s,true);}
    private void end(String s,boolean flushOnExit){
        running=false;token++;inFlight=false;handler.removeCallbacksAndMessages(null);
        if(flushOnExit&&store!=null)flushResults(true);
        if(dirty&&(!mergedFinalOnly||index>=total))s+=" | Son kayıt başarısız: "+lastSaveError;
        if(remote!=null)try{remote.send(Message.obtain(null,PlayerService.STOP));}catch(Exception ignored){}
        disconnect();closeStore();passed.clear();bestUrl.clear();bestQuality.clear();currentUrl=null;currentName=null;currentCountry=null;status=s;
        synchronized(QUEUE_LOCK){
            // A later START may already be queued; never stop it or discard its command.
            if(stopSelfResult(handledStartId))stopForeground(true);
        }
    }
    @Override public void onDestroy(){
        destroyed=true;if(instance==this){running=false;instance=null;}
        handler.post(()->{token++;inFlight=false;handler.removeCallbacksAndMessages(null);disconnect();closeStore();passed.clear();bestUrl.clear();bestQuality.clear();worker.quitSafely();});super.onDestroy();
    }
    @Override public IBinder onBind(Intent i){return null;}
}
