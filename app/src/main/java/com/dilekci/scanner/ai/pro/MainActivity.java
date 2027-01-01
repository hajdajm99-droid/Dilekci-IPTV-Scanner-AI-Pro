package com.dilekci.scanner.ai.pro;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.graphics.Color;
import android.widget.*;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.*;
import java.text.Normalizer;

public class MainActivity extends Activity {
    private android.view.SurfaceView preview;
    private boolean visible;
    private static final int MAX_SCAN_CHANNELS=50000;
    private boolean preparingScan=false;
    private TextView status;
    private TextView result;
    private String lastResearchReport="Henüz araştırma sonucu yok.";
    private final Handler timer = new Handler(Looper.getMainLooper());
    private static byte[] bounded(InputStream in,int limit) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;
        while((n=in.read(b))!=-1){if(out.size()+n>limit)throw new IOException("Boyut sınırı");out.write(b,0,n);}return out.toByteArray();
    }
    private boolean validStream(String value){
        if(value==null || value.length()>16384)return false;
        try{java.net.URI u=new java.net.URI(value);return ("https".equalsIgnoreCase(u.getScheme())||"http".equalsIgnoreCase(u.getScheme()))&&u.getHost()!=null;}catch(Exception e){return false;}
    }
    // M3U metadata: keep legacy string records readable; only tagged entries use JSON.
    private static final String M3U_META="\u001eM3U6:";
    private static int extinfComma(String line){
        boolean quoted=false;
        for(int i=0;i<line.length();i++){char ch=line.charAt(i);if(ch=='"')quoted=!quoted;else if(ch==','&&!quoted)return i;}
        return -1;
    }
    private static String m3uAttribute(String header,String key){
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?:^|\\s)"+key+"\\s*=\\s*\"([^\"]*)\"",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(header);
        return m.find()?m.group(1).trim():"";
    }
    private static String parseExtinf(String line){
        int comma=extinfComma(line);String name=comma<0?"Kanal":line.substring(comma+1).trim();
        if(name.isEmpty())name="Kanal";
        String header=comma<0?line:line.substring(0,comma);
        String country=m3uAttribute(header,"tvg-country"),category=m3uAttribute(header,"group-title");
        if(country.isEmpty()&&category.isEmpty())return name;
        try{return M3U_META+new JSONObject().put("name",name).put("country",country).put("category",category).toString();}catch(JSONException e){return name;}
    }
    private static JSONObject channelMetadata(String value){
        if(value!=null&&value.startsWith(M3U_META))try{return new JSONObject(value.substring(M3U_META.length()));}catch(JSONException ignored){}
        return null;
    }
    private static String channelName(String value){
        JSONObject meta=channelMetadata(value);return meta==null?(value==null?"Kanal":value):meta.optString("name","Kanal");
    }
    private static String cleanM3u(String value){return value.replace('\r',' ').replace('\n',' ');}
    private static String extinfLine(String value){
        JSONObject meta=channelMetadata(value);StringBuilder line=new StringBuilder("#EXTINF:-1");
        if(meta!=null){String country=cleanM3u(meta.optString("country")).replace('"',' '),category=cleanM3u(meta.optString("category")).replace('"',' ');
            if(!country.isEmpty())line.append(" tvg-country=\"").append(country).append('"');
            if(!category.isEmpty())line.append(" group-title=\"").append(category).append('"');}
        String name=cleanM3u(channelName(value)).trim();return line.append(',').append(name.isEmpty()?"Kanal":name).toString();
    }
    private void parseLocal(byte[] bytes,LinkedHashMap<String,String> found){
        String text=new String(bytes,StandardCharsets.UTF_8);String name="Kanal";
        if(text.contains("#EXT-X-"))return;
        try(BufferedReader reader=new BufferedReader(new StringReader(text))){String raw;while((raw=reader.readLine())!=null){
            String line=raw.replace("\uFEFF", "").trim();
            if(line.startsWith("#EXTINF:")){name=parseExtinf(line);}
            else if(!line.isEmpty()&&!line.startsWith("#")){if(validStream(line))found.putIfAbsent(line,name.isEmpty()?"Kanal":name);name="Kanal";}
        }}catch(IOException ignored){}
    }


    // World TV transfer (isolated from the existing AI, folder and manual scan UI).
    // Protocol: explicit Activity launched for result; one granted content URI.
    private static final String WORLD_TV_TRANSFER="com.dilekci.scanner.ai.pro.IMPORT_APPROVED_M3U";
    private static final String WORLD_TV_PACKAGE="com.dilekci.worldtv.premium";
    private static final int WORLD_TV_TRANSFER_LIMIT=16*1024*1024;
    private static final String WORLD_TV_HANDLED_STATE="world_tv_transfer_handled_v1";
    private Intent pendingWorldTvIntent;
    private WorldTvTransferBatch pendingWorldTvBatch;
    private String pendingWorldTvMessage;
    private boolean worldTvResumed;
    private boolean worldTvHandled;
    private static final String WORLD_TV_FOLDER_PREFIX="World TV Aktarımı • ";
    // A transfer opens a second Activity in the sender's task. Protect the
    // existing atomic folder file against stale snapshots in either instance.
    // All folder transactions and these revision counters run on the UI thread.
    private static final Object FOLDER_STORAGE_LOCK=new Object();
    private static volatile long folderRevision;
    private static volatile long lastWorldTvFolderRevision;
    private static volatile String lastWorldTvFolderId;
    private long seenFolderRevision;

    private static boolean isWorldTvTransfer(Intent intent){
        return intent!=null && WORLD_TV_TRANSFER.equals(intent.getAction());
    }

    // Exact, pre-existing public broadcaster seed manifests from World TV.
    // A channel name alone is never sufficient evidence of its source.
    private static Map<String,String[]> worldTvApprovedSources(){
        Map<String,String[]> sources=new HashMap<>();
        sources.put("https://dwamdstream102.akamaized.net/hls/live/2015525/dwstream102/index.m3u8", new String[]{"DW English","DE","haber"});
        sources.put("https://live.france24.com/hls/live/2037218/F24_EN_HI_HLS/master_2300.m3u8", new String[]{"France 24 English","FR","haber"});
        sources.put("https://linear901-oo-hls0-prd-gtm.delivery.skycdp.com/17501/sde-fast-skynews/master.m3u8", new String[]{"Sky News","GB","haber"});
        sources.put("https://cbsn-us.cbsnstream.cbsnews.com/out/v1/55a8648e8f134e82a470f83d562deeca/master.m3u8", new String[]{"CBS News 24/7","US","haber"});
        sources.put("https://hls.savoir.media/live/stream.m3u8", new String[]{"Savoir Média","CA","belgesel"});
        sources.put("https://abc-news-dmd-streams-1.akamaized.net/out/v1/abc83881886746b0802dc3e7ca2bc792/index.m3u8", new String[]{"ABC News Australia","AU","haber"});
        sources.put("https://media-tyo.hls.nhkworld.jp/hls/w/live/master.m3u8", new String[]{"NHK WORLD-JAPAN","JP","haber"});
        sources.put("https://amdlive-ch01-ctnd-com.akamaized.net/arirang_1ch/smil:arirang_1ch.smil/playlist.m3u8", new String[]{"Arirang TV","KR","ulusal"});
        sources.put("https://vivo.canaloncelive.tv/securepkgr3/oncemexico/playlist.m3u8", new String[]{"Canal Once","MX","eğitim"});
        sources.put("https://tvr-international.lg.mncdn.com/tvrinternational/smil:tvrinternational.smil/playlist.m3u8", new String[]{"TVR International","RO","ulusal"});
        sources.put("https://oe24.mdn.ors.at/live/eds/oe24tv_hd/hls_nodrm/oe24tv_hd-nodrm.m3u8", new String[]{"oe24 TV","AT","haber"});
        sources.put("https://ms01.w24.at/W24/smil:liveevent.smil/playlist.m3u8", new String[]{"W24","AT","yerel"});
        sources.put("https://streaming14.huberwebmedia.at/LiveApp/streams/livestream.m3u8", new String[]{"Tirol TV","AT","yerel"});
        // DLTV public distance-learning broadcasts: https://dltv.ac.th/streaming
        sources.put("https://cdn-live.dltv.ac.th/dltv01.m3u8", new String[]{"DLTV 1","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv02.m3u8", new String[]{"DLTV 2","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv03.m3u8", new String[]{"DLTV 3","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv04.m3u8", new String[]{"DLTV 4","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv05.m3u8", new String[]{"DLTV 5","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv06.m3u8", new String[]{"DLTV 6","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv07.m3u8", new String[]{"DLTV 7","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv08.m3u8", new String[]{"DLTV 8","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv09.m3u8", new String[]{"DLTV 9","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv10.m3u8", new String[]{"DLTV 10","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv11.m3u8", new String[]{"DLTV 11","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv12.m3u8", new String[]{"DLTV 12","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv13.m3u8", new String[]{"DLTV 13","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv14.m3u8", new String[]{"DLTV 14","TH","eğitim"});
        sources.put("https://cdn-live.dltv.ac.th/dltv15.m3u8", new String[]{"DLTV 15","TH","eğitim"});
        // Public news/sports candidate endpoints, fixed exact matches.
        sources.put("https://live.france24.com/hls/live/2037222-b/F24_AR_HI_HLS/master_5000.m3u8", new String[]{"France 24 Arabic","FR","haber"});
        sources.put("https://live.france24.com/hls/live/2037220-b/F24_ES_HI_HLS/master_5000.m3u8", new String[]{"France 24 Español","FR","haber"});
        sources.put("https://directes-tv-int.3catdirectes.cat/live-content/canal324-hls/master.m3u8", new String[]{"3CatInfo","ES","haber"});
        sources.put("https://directes-tv-int.3catdirectes.cat/live-content/esport3-hls/master.m3u8", new String[]{"Esport3","ES","spor"});
        // Publisher documents direct IPTV playback: https://tv.vectorstudios.uk/about.html
        sources.put("https://stream.vectorstudios.uk/stream/channels/ed2cdf9d-a6e6-4750-bf47-14151e113333.m3u8?mode=hls", new String[]{"VectorText","GB","haber"});
        // Existing FINAL 153 World TV publisher-documented public affairs candidates.
        sources.put("https://pspcr-ott-live.ssl.cdn.cra.cz/channels/ps-stream1/playlist/cze.m3u8", new String[]{"Çekya Parlamentosu 1 - Genel Kurul","CZ","haber"});
        sources.put("https://pspcr-ott-live.ssl.cdn.cra.cz/channels/ps-stream2/playlist/cze.m3u8", new String[]{"Çekya Parlamentosu 2 - Basın Toplantısı","CZ","haber"});
        sources.put("https://pspcr-ott-live.ssl.cdn.cra.cz/channels/ps-stream3/playlist/cze.m3u8", new String[]{"Çekya Parlamentosu 3 - Komisyon / Seminer","CZ","haber"});
        sources.put("https://pspcr-ott-live.ssl.cdn.cra.cz/channels/ps-stream4/playlist/cze.m3u8", new String[]{"Çekya Parlamentosu 4 - Komisyon / Seminer","CZ","haber"});
        sources.put("https://pspcr-ott-live.ssl.cdn.cra.cz/channels/ps-stream5/playlist/cze.m3u8", new String[]{"Çekya Parlamentosu 5 - Komisyon / Seminer","CZ","haber"});
        // FINAL 189: exact publisher-documented World TV candidates.
        sources.put("https://h056.video-stream-hosting.de/medienasa-live/_definst_/rbw_high/playlist.m3u8", new String[]{"RBW Regionalfernsehen","DE","yerel"});
        sources.put("https://h056.video-stream-hosting.de/medienasa-live/_definst_/ran1_high/playlist.m3u8", new String[]{"RAN1 Regionalfernsehen","DE","yerel"});
        sources.put("https://erz.maximbroadcast.net/iptv/channel/1.m3u8?mode=segmenter", new String[]{"ERZ TV","MX","çocuk"});
        sources.put("https://erz.maximbroadcast.net/iptv/channel/2.m3u8", new String[]{"EkusTV Junior","MX","çocuk"});
        return sources;
    }

    private static final class WorldTvTransferBatch {
        final LinkedHashMap<String,String> entries=new LinkedHashMap<>();
        int excluded;
        int duplicates;
    }

    private static WorldTvTransferBatch parseWorldTvTransfer(byte[] bytes)throws IOException{
        WorldTvTransferBatch batch=new WorldTvTransferBatch();
        Map<String,String[]> approved=worldTvApprovedSources();
        try(BufferedReader reader=new BufferedReader(new InputStreamReader(
                new ByteArrayInputStream(bytes),StandardCharsets.UTF_8))){
            String first=reader.readLine();
            if(first==null||!first.replace("\uFEFF","").trim().equals("#EXTM3U"))
                throw new IOException("Geçerli M3U liste başlığı yok.");
            String pending=null;
            int rows=0;
            String line;
            while((line=reader.readLine())!=null){
                line=line.trim();
                if(line.isEmpty())continue;
                if(line.startsWith("#EXT-X-"))
                    throw new IOException("Kanal listesi yerine tekil HLS manifesti gönderildi.");
                if(line.startsWith("#EXTINF:")){
                    if(pending!=null)batch.excluded++;
                    pending=line;
                    continue;
                }
                if(line.startsWith("#")){
                    // Discard unexpected directives; never transmit headers, cookies,
                    // playback options, or authorization information to the scanner.
                    if(pending!=null){batch.excluded++;pending=null;}
                    continue;
                }
                if(++rows>MAX_SCAN_CHANNELS)throw new IOException("En fazla 50.000 kanal gönderilebilir.");
                String[] source=approved.get(line);
                if(pending==null||source==null){
                    batch.excluded++;
                }else{
                    String supplied=parseExtinf(pending);
                    JSONObject meta=channelMetadata(supplied);
                    String country=meta==null?"":meta.optString("country");
                    String category=meta==null?"":meta.optString("category");
                    String label=java.text.Normalizer.normalize(channelName(supplied)+" "+category,
                        java.text.Normalizer.Form.NFD).replaceAll("\\p{M}","").toLowerCase(Locale.ROOT);
                    boolean blocked=label.matches(".*(?:18\\s*\\+|\\bxxx\\b|\\badult\\b|porn|erotik|erotic|yetiskin|nsfw).*");
                    if(blocked||(!country.isEmpty()&&!source[1].equalsIgnoreCase(country))){
                        batch.excluded++;
                    }else if(batch.entries.containsKey(line)){
                        batch.duplicates++;
                    }else{
                        try{
                            // Canonical metadata for the approved exact source.
                            String value=M3U_META+new JSONObject().put("name",source[0])
                                .put("country",source[1]).put("category",source[2]).toString();
                            batch.entries.put(line,value);
                        }catch(JSONException e){throw new IOException("Kanal bilgisi okunamadı.",e);}
                    }
                }
                pending=null;
            }
            if(pending!=null)batch.excluded++;
        }
        return batch;
    }

    private void finishWorldTvInput(){
        worldTvHandled=true;
        setIntent(new Intent(this,MainActivity.class));
    }

    private void worldTvTransferMessage(String message){
        if(isDestroyed()||isFinishing())return;
        finishWorldTvInput();
        pendingWorldTvMessage=message;
        result.setText(message);
        resumeWorldTvTransfer();
    }

    // The original transfer ran while onCreate was still starting. Its
    // callback could be discarded before the Activity became visible.
    // Read only after onResume; retain a completed read until the next resume.
    private void resumeWorldTvTransfer(){
        if(!worldTvResumed||!visible||isDestroyed()||isFinishing())return;
        if(pendingWorldTvMessage!=null){
            String message=pendingWorldTvMessage;
            pendingWorldTvMessage=null;
            new android.app.AlertDialog.Builder(this)
                .setTitle("World TV • M3U aktarımı").setMessage(message)
                .setPositiveButton("Kapat",null).show();
            return;
        }
        if(pendingWorldTvIntent!=null){
            Intent intent=pendingWorldTvIntent;
            pendingWorldTvIntent=null;
            receiveWorldTvTransfer(intent);
            return;
        }
        if(pendingWorldTvBatch==null)return;
        WorldTvTransferBatch batch=pendingWorldTvBatch;
        pendingWorldTvBatch=null;
        if(batch.entries.isEmpty()){
            preparingScan=false;
            worldTvTransferMessage("Onaylı kamu yayıncısı adresi bulunamadı. Tarama başlatılmadı.");
            return;
        }
        saveWorldTvTransferFolder(batch);
    }

    private void receiveWorldTvTransfer(Intent intent){
        if(!isWorldTvTransfer(intent)||worldTvHandled)return;
        if(!WORLD_TV_PACKAGE.equals(getCallingPackage())){
            worldTvTransferMessage("World TV aktarım kaynağı doğrulanamadı.");return;
        }
        final Uri uri=intent.getData();
        final android.content.ClipData clip=intent.getClipData();
        if(uri==null||!"content".equals(uri.getScheme())||
            (clip!=null&&(clip.getItemCount()!=1||!uri.equals(clip.getItemAt(0).getUri())))||
            (intent.getFlags()&Intent.FLAG_GRANT_READ_URI_PERMISSION)==0||
            checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),
                Intent.FLAG_GRANT_READ_URI_PERMISSION)!=android.content.pm.PackageManager.PERMISSION_GRANTED){
            worldTvTransferMessage("World TV dosyasını okuma izni alınamadı.");return;
        }
        if(preparingScan||!storageOK){
            worldTvTransferMessage("Mevcut kayıtlar veya işlem müsait değil. World TV dosyası değiştirilmedi.");return;
        }
        preparingScan=true;
        result.setText("World TV listesi kontrol ediliyor...");
        new Thread(()->{
            WorldTvTransferBatch prepared=null;
            String error=null;
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("World TV dosyası açılamadı.");
                prepared=parseWorldTvTransfer(bounded(in,WORLD_TV_TRANSFER_LIMIT));
            }catch(SecurityException e){error="World TV dosyasının okuma izni reddedildi. Dosya İndirilenler'de korundu.";}
            catch(IOException e){error="World TV listesi okunamadı veya biçimi geçersiz.";}
            catch(Exception e){error="World TV aktarımı işlenemedi. Dosya İndirilenler'de korundu.";}
            final WorldTvTransferBatch batch=prepared;
            final String failure=error;
            runOnUiThread(()->{
                if(isDestroyed()||isFinishing()){preparingScan=false;return;}
                if(failure!=null){preparingScan=false;worldTvTransferMessage(failure);return;}
                pendingWorldTvBatch=batch;
                resumeWorldTvTransfer();
            });
        },"DilekciWorldTvRead").start();
    }

    private static String worldTvFolderTitle(WorldTvTransferBatch batch){
        LinkedHashSet<String> countries=new LinkedHashSet<>();
        for(String entry:batch.entries.values()){
            JSONObject meta=channelMetadata(entry);
            if(meta!=null&&!meta.optString("country").isEmpty())countries.add(meta.optString("country"));
        }
        String name=countries.size()==1?new Locale("",countries.iterator().next()).getDisplayCountry(new Locale("tr","TR")):
            countries.isEmpty()?"Kanal listesi":"Çoklu ülke";
        return WORLD_TV_FOLDER_PREFIX+name;
    }

    private static final class WorldTvFolderReceipt {
        final String id;
        final boolean alreadySaved;
        WorldTvFolderReceipt(String id,boolean alreadySaved){
            this.id=id;this.alreadySaved=alreadySaved;
        }
    }

    // Shared atomic transaction; the provider never starts an Activity or scan.
    private static WorldTvFolderReceipt commitWorldTvFolder(android.content.Context context,
                                                            WorldTvTransferBatch batch)throws IOException{
        if(batch.entries.isEmpty())throw new IOException("Onaylı kanal bulunamadı.");
        synchronized(FOLDER_STORAGE_LOCK){
            LinkedHashMap<String,LinkedHashMap<String,String>> latest=readFolderStorage(context);
            // Avoid duplicate folders on a lost reply or a manual retry.
            for(Map.Entry<String,LinkedHashMap<String,String>> item:latest.entrySet()){
                if(item.getKey().startsWith(WORLD_TV_FOLDER_PREFIX)&&item.getValue().equals(batch.entries))
                    return new WorldTvFolderReceipt(item.getKey(),true);
            }
            String id=worldTvFolderTitle(batch)+" - "+new java.text.SimpleDateFormat("dd.MM HH:mm:ss",Locale.ROOT).format(new Date())+
                " - "+UUID.randomUUID().toString().substring(0,8);
            latest.put(id,new LinkedHashMap<>(batch.entries));
            if(!writeFolderStorage(context,latest))throw new IOException("Klasör kaydedilemedi.");
            lastWorldTvFolderId=id;
            lastWorldTvFolderRevision=folderRevision+1;
            folderRevision=lastWorldTvFolderRevision;
            return new WorldTvFolderReceipt(id,false);
        }
    }

    // Compatibility with sender #132; the new sender uses only the provider.
    private void saveWorldTvTransferFolder(WorldTvTransferBatch batch){
        if(!worldTvResumed||isFinishing()||isDestroyed()){
            pendingWorldTvBatch=batch;
            return;
        }
        try{
            WorldTvFolderReceipt receipt=commitWorldTvFolder(this,batch);
            if(refreshWorldTvFoldersFromDisk()){
                selected.clear();selected.add(receipt.id);
            }
            preparingScan=false;finishWorldTvInput();setResult(RESULT_OK);
            renderFolders();
            result.append("\nWorld TV: "+batch.entries.size()+" kanal kaydedildi. Kalite testi bekleniyor.");
            pendingWorldTvMessage="ÜLKELER VE KANALLAR bölümüne kaydedildi: "+worldTvFolderTitle(batch)+
                "\nOnaylı kanal: "+batch.entries.size()+"\nKabul edilmeyen: "+batch.excluded+
                "\n\nTarama otomatik başlatılmadı. Seçili listeyi KALİTE TESTİNİ BAŞLAT düğmesiyle tarayabilirsiniz.";
            resumeWorldTvTransfer();
        }catch(Exception e){
            preparingScan=false;
            worldTvTransferMessage("Klasör kaydedilemedi. Önceki kayıtlar ve World TV dosyası korundu.");
        }
    }

    // Registered as a public static nested class in the manifest. All other
    // ContentProvider operations are unsupported; only the verified World TV
    // package may deliver a temporarily granted, existing Downloads M3U.
    public static final class WorldTvInboxProvider extends android.content.ContentProvider {
        private static final String METHOD="deliverApprovedM3u";
        @Override public boolean onCreate(){return true;}

        private static Bundle reply(boolean ok,String message,int accepted,int excluded,boolean already){
            Bundle out=new Bundle();
            out.putBoolean("saved",ok);out.putString("message",message);
            out.putInt("accepted",accepted);out.putInt("excluded",excluded);
            out.putBoolean("already_saved",already);
            return out;
        }

        @Override public Bundle call(String method,String arg,Bundle extras){
            if(!METHOD.equals(method)||!WORLD_TV_PACKAGE.equals(getCallingPackage()))
                throw new SecurityException("Yetkisiz aktarım.");
            if(extras==null)return reply(false,"Dosya adresi eksik.",0,0,false);
            android.os.Parcelable supplied=extras.getParcelable("source_uri");
            if(!(supplied instanceof Uri))return reply(false,"Dosya adresi geçersiz.",0,0,false);
            Uri uri=(Uri)supplied;
            List<String> path=uri.getPathSegments();
            if(!"content".equals(uri.getScheme())||!"media".equals(uri.getAuthority())||
               path.size()!=3||!"downloads".equals(path.get(1))||!path.get(2).matches("[0-9]+"))
                return reply(false,"Yalnızca İndirilenler M3U dosyası kabul edilir.",0,0,false);
            android.content.Context context=getContext();
            if(context==null)return reply(false,"Scanner hazır değil.",0,0,false);
            final long identity=android.os.Binder.clearCallingIdentity();
            try{
                // The sender grants only this individual MediaStore URI.
                if(context.checkUriPermission(uri,android.os.Process.myPid(),android.os.Process.myUid(),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION)!=android.content.pm.PackageManager.PERMISSION_GRANTED)
                    return reply(false,"Dosya okuma izni doğrulanamadı.",0,0,false);
                WorldTvTransferBatch batch;
                try(InputStream in=context.getContentResolver().openInputStream(uri)){
                    if(in==null)return reply(false,"Dosya açılamadı.",0,0,false);
                    batch=parseWorldTvTransfer(bounded(in,WORLD_TV_TRANSFER_LIMIT));
                }
                if(batch.entries.isEmpty())
                    return reply(false,"Onaylı kamu yayıncısı adresi bulunamadı.",0,batch.excluded,false);
                WorldTvFolderReceipt receipt=commitWorldTvFolder(context,batch);
                return reply(true,receipt.alreadySaved?"Liste zaten kayıtlı.":"Ülkeler ve Kanallar bölümüne kaydedildi.",
                    batch.entries.size(),batch.excluded,receipt.alreadySaved);
            }catch(SecurityException e){
                return reply(false,"Dosya okuma izni reddedildi.",0,0,false);
            }catch(Exception e){
                return reply(false,"Dosya okunamadı veya kayıt tamamlanamadı.",0,0,false);
            }finally{android.os.Binder.restoreCallingIdentity(identity);}
        }
        @Override public android.database.Cursor query(Uri u,String[] p,String sel,String[] args,String order){
            throw new UnsupportedOperationException();
        }
        @Override public String getType(Uri uri){return null;}
        @Override public Uri insert(Uri u,android.content.ContentValues v){throw new UnsupportedOperationException();}
        @Override public int delete(Uri u,String sel,String[] args){throw new UnsupportedOperationException();}
        @Override public int update(Uri u,android.content.ContentValues v,String sel,String[] args){throw new UnsupportedOperationException();}
    }

    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);
        // getCallingPackage() refers to the original launch, not a reused
        // instance's later Intent. Require a fresh, authenticated launch.
        if(isWorldTvTransfer(intent))
            worldTvTransferMessage("Aktarım için World TV uygulamasından yeni gönderim başlatın.");
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        loadAiSettings();
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(8),dp(6),dp(8),dp(6));
        layout.setBackgroundColor(Color.rgb(15,23,42));
        addText(layout,"DİLEKÇİ IPTV SCANNER AI PRO",16);
        addText(layout,"V10 - Ülke bazlı arama testi",12);
        EditText command = new EditText(this);
        command.setSingleLine(true);
        command.setTextColor(Color.WHITE);
        command.setHintTextColor(Color.LTGRAY);
        command.setHint("Örn. Almanya kanallarını ara");
        command.setTextSize(14); layout.addView(command,new LinearLayout.LayoutParams(-1,dp(34)));
        Button countrySearch=new Button(this); countrySearch.setText("ÜLKE BAZLI KANAL ARA"); LinearLayout aiRow=new LinearLayout(this); aiRow.setOrientation(LinearLayout.HORIZONTAL); layout.addView(aiRow,new LinearLayout.LayoutParams(-1,dp(34)));
        countrySearch.setTextSize(12); aiRow.addView(countrySearch,new LinearLayout.LayoutParams(0,-1,1));
        Button aiSettings = new Button(this); aiSettings.setText("AI MERKEZİ / AYARLAR"); aiSettings.setTextSize(12); aiRow.addView(aiSettings,new LinearLayout.LayoutParams(0,-1,1));
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setTextColor(Color.WHITE);
        address.setHintTextColor(Color.LTGRAY);
        address.setHint("HTTPS M3U / M3U8 adresi");
        address.setTextSize(14); layout.addView(address,new LinearLayout.LayoutParams(-1,dp(34)));
        Button download = new Button(this);
        download.setText("M3U İNDİR VE LİSTELE");
        addFixedButton(layout,download);
        aiSettings.setOnClickListener(v -> showAiCenter(command,countrySearch,download));
        Button xtream = new Button(this); xtream.setText("XTREAM CODES (İZİNLİ HESAP)"); addFixedButton(layout,xtream);
        xtream.setOnClickListener(v -> {
            LinearLayout fields=new LinearLayout(this); fields.setOrientation(LinearLayout.VERTICAL);
            EditText server=new EditText(this); server.setHint("https://sunucu:port"); server.setSingleLine(true); fields.addView(server);
            EditText user=new EditText(this); user.setHint("Kullanıcı adı"); user.setSingleLine(true); fields.addView(user);
            EditText pass=new EditText(this); pass.setHint("Şifre"); pass.setSingleLine(true); pass.setInputType(129); fields.addView(pass);
            new android.app.AlertDialog.Builder(this).setTitle("İzinli Xtream hesabı").setMessage("Yalnızca sağlayıcınızın izin verdiği hesabı kullanın. Liste adresi giriş bilgilerinizi içerebilir; paylaşmayın.").setView(fields).setNegativeButton("İptal",null).setPositiveButton("Listeyi yükle",(d,w)->{
                try {
                    URL base=new URL(server.getText().toString().trim());
                    if(!"https".equalsIgnoreCase(base.getProtocol())||base.getHost().isEmpty()||base.getUserInfo()!=null||base.getQuery()!=null||base.getRef()!=null||user.length()==0||pass.length()==0)throw new IOException();
                    String link=base.toExternalForm().replaceAll("/+$","")+"/get.php?username="+Uri.encode(user.getText().toString())+"&password="+Uri.encode(pass.getText().toString())+"&type=m3u_plus&output=m3u8";
                    address.setText(link); download.performClick(); address.setText("");
                }catch(Exception e){Toast.makeText(this,"HTTPS sunucu ve hesap bilgilerini kontrol edin.",Toast.LENGTH_LONG).show();}
            }).show();
        });
        result = new TextView(this); result.setTextColor(Color.WHITE); result.setTextSize(14); result.setText("Yayın listesi bekleniyor.");
        countrySearch.setOnClickListener(v -> {
            String query=command.getText().toString().trim();
            dispatchCommonAi(query,countrySearch,download);
        });

        download.setOnClickListener(v -> {
            String input = address.getText().toString().trim();
            download.setEnabled(false); countrySearch.setEnabled(false);
            result.setText("Liste indiriliyor...");
            new Thread(() -> {
                try {
                    URL url = new URL(input);
                    if (!"https".equalsIgnoreCase(url.getProtocol()) || url.getUserInfo()!=null) throw new IOException("HTTPS adresi gerekli.");
                    HttpsURLConnection connection = (HttpsURLConnection)url.openConnection();
                    connection.setInstanceFollowRedirects(false);
                    connection.setConnectTimeout(12000);
                    connection.setReadTimeout(12000);
                    byte[] bytes;
                    try {
                        if(connection.getResponseCode()!=200) throw new IOException("Kaynak HTTP yanıtı: "+connection.getResponseCode());
                        try(InputStream stream=connection.getInputStream(); ByteArrayOutputStream out=new ByteArrayOutputStream()) {
                            byte[] buffer=new byte[8192]; int n;
                            while((n=stream.read(buffer))!=-1) {
                                if(out.size()+n>16*1024*1024) throw new IOException("Liste 16 MB sınırını aşıyor.");
                                out.write(buffer,0,n);
                            }
                            bytes=out.toByteArray();
                        }
                    } finally { connection.disconnect(); }
                    String text=new String(bytes,StandardCharsets.UTF_8);
                    // Missing playlist header is repaired in the parsed copy.
                    boolean directHls=text.contains("#EXT-X-");
                    LinkedHashMap<String,String> channels=new LinkedHashMap<>();
                    String name=null;
                    if(directHls) channels.put(url.toExternalForm(),"HLS yayın");
                    if(!directHls) try(BufferedReader reader=new BufferedReader(new StringReader(text))) {String raw;while((raw=reader.readLine())!=null) {
                        String line=raw.replace("\uFEFF", "").trim();
                        if(line.startsWith("#EXTINF:")) { name=parseExtinf(line); }
                        else if(!line.isEmpty()&&!line.startsWith("#")) {
                            URL channel;
                            try { channel=new URL(url,line); } catch(Exception e){name=null;continue;}
                            if("https".equalsIgnoreCase(channel.getProtocol())||"http".equalsIgnoreCase(channel.getProtocol())) {
                                String key=channel.toExternalForm();
                                if(validStream(key)&&!channels.containsKey(key)) channels.put(key,name==null||name.isEmpty()?"Kanal":name);
                            }
                            name=null;
                        }
                    }
                    }
                    if(channels.isEmpty()) throw new IOException("Kanal adresi bulunamadı.");
                    try(FileOutputStream file=openFileOutput("indirilen_liste.m3u",MODE_PRIVATE)) { file.write(bytes); }
                    runOnUiThread(()->{addFolder("M3U / Xtream",channels);download.setEnabled(true);countrySearch.setEnabled(true);});
                } catch(Exception e) { runOnUiThread(()->{result.setText("Liste indirilemedi veya okunamadı. HTTPS adresini ve liste biçimini kontrol edin.");download.setEnabled(true);countrySearch.setEnabled(true);}); }
            }).start();
        });
        LinearLayout jsonRow=new LinearLayout(this);jsonRow.setOrientation(LinearLayout.HORIZONTAL);
        layout.addView(jsonRow,new LinearLayout.LayoutParams(-1,dp(34)));
        Button extra=new Button(this);extra.setText("İZİNLİ EK KATALOG");extra.setTextSize(11);extra.setMaxLines(2);extra.setMinHeight(0);extra.setMinimumHeight(0);extra.setPadding(dp(3),0,dp(3),0);
        jsonRow.addView(extra,new LinearLayout.LayoutParams(0,-1,1));extra.setOnClickListener(v->showExtraCatalogs());
        Button jsonInbox=new Button(this);jsonInbox.setText("JSON YÜKLE / KAYDET");jsonInbox.setTextSize(11);jsonInbox.setMaxLines(2);jsonInbox.setMinHeight(0);jsonInbox.setMinimumHeight(0);jsonInbox.setPadding(dp(3),0,dp(3),0);
        jsonRow.addView(jsonInbox,new LinearLayout.LayoutParams(0,-1,1));jsonInbox.setOnClickListener(v->showJsonInboxMenu());
        Button local = new Button(this); local.setText("DOSYADAN YÜKLE (M3U / M3U8 / TXT / ZIP / RAR)"); addFixedButton(layout,local);
        local.setOnClickListener(v -> { Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT); pick.setType("*/*"); pick.addCategory(Intent.CATEGORY_OPENABLE); pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true); startActivityForResult(pick,61); });
        Button scan=new Button(this); scan.setText("KALİTE TESTİNİ BAŞLAT"); addFixedButton(layout,scan);
        scan.setOnClickListener(v -> chooseScanMode());
        Button stop=new Button(this); stop.setText("TARAMAYI DURDUR"); addFixedButton(layout,stop); stop.setOnClickListener(v -> chooseStopMode());
        Button merge=new Button(this); merge.setText("SEÇİLENLERİ BİRLEŞTİR"); addFixedButton(layout,merge); merge.setOnClickListener(v->mergeFolders());
        Button delete=new Button(this); delete.setText("SEÇİLENLERİ SİL"); addFixedButton(layout,delete); delete.setOnClickListener(v->deleteFolders());
        LinearLayout exportRow=new LinearLayout(this); exportRow.setOrientation(LinearLayout.HORIZONTAL);
        layout.addView(exportRow,new LinearLayout.LayoutParams(-1,dp(34)));
        Button researchResults=new Button(this); researchResults.setText("TARAMA SONUÇ ÇİZELGESİ"); researchResults.setTextSize(11); researchResults.setMaxLines(2); exportRow.addView(researchResults,new LinearLayout.LayoutParams(0,-1,1)); researchResults.setOnClickListener(v->showScanReport());
        Button exportLast=new Button(this); exportLast.setText("M3U DIŞA AKTAR"); exportLast.setTextSize(11); exportLast.setMaxLines(2); exportRow.addView(exportLast,new LinearLayout.LayoutParams(0,-1,1)); exportLast.setOnClickListener(v->exportLastScan());
        Button countryBrowser=new Button(this); countryBrowser.setText("ÜLKELER VE KANALLAR"); addFixedButton(layout,countryBrowser);
        countryBrowser.setOnClickListener(v->showCountryBrowser());
        ScrollView scroll=new ScrollView(this); scroll.setFillViewport(true); scroll.setFocusable(true); scroll.addView(result,new ScrollView.LayoutParams(-1,-2));
        layout.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.HORIZONTAL); root.setBackgroundColor(Color.rgb(15,23,42));
        root.addView(layout,new LinearLayout.LayoutParams(0,-1, 4));
        LinearLayout right=new LinearLayout(this); right.setOrientation(LinearLayout.VERTICAL); right.setPadding(12,20,12,12);
        addText(right,"CANLI TV ÖNİZLEME",20); preview=new android.view.SurfaceView(this); preview.getHolder().addCallback(new android.view.SurfaceHolder.Callback(){ public void surfaceCreated(android.view.SurfaceHolder h){if(visible)ScanService.setPreview(h.getSurface());} public void surfaceChanged(android.view.SurfaceHolder h,int f,int w,int z){if(visible)ScanService.setPreview(h.getSurface());} public void surfaceDestroyed(android.view.SurfaceHolder h){ScanService.setPreview(null);} }); right.addView(preview,new LinearLayout.LayoutParams(-1,0,3));
        // Reserve a scrolling status area: phase/counter text must not resize the video surface.
        // Keep genuine SurfaceHolder changes and the PlayerService strict verification unchanged.
        ScrollView scanStatusPanel=new ScrollView(this);
        scanStatusPanel.setFillViewport(true);
        scanStatusPanel.setFocusable(true);
        status=new TextView(this);
        status.setText("Tarama bekleniyor");
        status.setTextSize(18);
        status.setTextColor(Color.WHITE);
        scanStatusPanel.addView(status,new ScrollView.LayoutParams(-1,-2));
        right.addView(scanStatusPanel,new LinearLayout.LayoutParams(-1,0,1));
        root.addView(right,new LinearLayout.LayoutParams(0,-1,6)); setContentView(root); loadFolders();
        // Keep the latest transferred folder ready for manual selection after a cold start.
        if(storageOK&&selected.isEmpty())for(String id:saved.keySet())
            if(id.startsWith(WORLD_TV_FOLDER_PREFIX)){selected.clear();selected.add(id);}
        renderFolders(); command.requestFocus();
        if(isWorldTvTransfer(getIntent())){
            worldTvHandled=state!=null&&state.getBoolean(WORLD_TV_HANDLED_STATE,false);
            if(worldTvHandled){
                setIntent(new Intent(this,MainActivity.class));
                result.setText("World TV aktarımı yeniden başlatılmadı; önceki işlem korundu.");
            }else{
                pendingWorldTvIntent=getIntent();
                result.setText("World TV dosya aktarımı bekleniyor...");
            }
        }else if(state==null && !ScanService.running) showStartup(root,command);
    }

    // V9: independent seven-second startup overlay; existing scanner is unchanged.
    private void showStartup(android.view.View root, android.view.View focus){
        android.widget.FrameLayout host=new android.widget.FrameLayout(this);
        if(root.getParent() instanceof android.view.ViewGroup)((android.view.ViewGroup)root.getParent()).removeView(root);
        setContentView(host);
        host.addView(root,new android.widget.FrameLayout.LayoutParams(-1,-1));
        root.setVisibility(android.view.View.INVISIBLE);
        android.view.View splash=new android.view.View(this){
            final android.graphics.Paint p=new android.graphics.Paint(3);
            final long start=android.os.SystemClock.uptimeMillis();
            @Override protected void onDraw(android.graphics.Canvas c){
                super.onDraw(c);
                float w=getWidth(),h=getHeight(),x=w/2,y=h*.39f,r=Math.min(w,h)*.19f;
                float t=Math.min(1f,(android.os.SystemClock.uptimeMillis()-start)/7000f);
                c.drawColor(Color.rgb(8,16,32));
                p.setStyle(android.graphics.Paint.Style.STROKE);p.setStrokeWidth(dp(2));p.setColor(Color.rgb(40,110,155));
                c.drawCircle(x,y,r,p);
                for(int i=-2;i<=2;i++){float k=i*r/3;c.drawOval(x-r,y+k-r*.12f,x+r,y+k+r*.12f,p);}
                float spin=(float)Math.abs(Math.cos(t*Math.PI*4));
                c.drawOval(x-r*spin,y-r,x+r*spin,y+r,p);
                p.setColor(Color.rgb(65,230,220));p.setStrokeWidth(dp(4));
                c.drawArc(x-r*1.16f,y-r*1.16f,x+r*1.16f,y+r*1.16f,t*1440,100,false,p);
                p.setStyle(android.graphics.Paint.Style.FILL);p.setTextAlign(android.graphics.Paint.Align.CENTER);
                p.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);p.setColor(Color.WHITE);p.setTextSize(Math.min(w/19,dp(36)));
                c.drawText("DİLEKÇİ IPTV SCANNER",x,h*.70f,p);
                p.setColor(Color.rgb(65,230,220));p.setTextSize(Math.min(w/23,dp(26)));c.drawText("AI PRO",x,h*.77f,p);
                p.setColor(Color.rgb(35,55,75));c.drawRoundRect(w*.2f,h*.85f,w*.8f,h*.86f,dp(4),dp(4),p);
                p.setColor(Color.rgb(65,230,220));c.drawRoundRect(w*.2f,h*.85f,w*(.2f+.6f*t),h*.86f,dp(4),dp(4),p);
                if(t<1f)postInvalidateOnAnimation();
            }
        };
        splash.setFocusableInTouchMode(true);splash.setClickable(true);
        host.addView(splash,new android.widget.FrameLayout.LayoutParams(-1,-1));splash.requestFocus();
        timer.postDelayed(()->{if(isFinishing()||isDestroyed())return;host.removeView(splash);root.setVisibility(android.view.View.VISIBLE);focus.requestFocus();},7000);
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request==JSON_INBOX_PICK){
            if(result==RESULT_OK&&data!=null){
                LinkedHashSet<Uri> files=new LinkedHashSet<>();
                if(data.getData()!=null)files.add(data.getData());
                android.content.ClipData clip=data.getClipData();
                if(clip!=null)for(int i=0;i<clip.getItemCount();i++){
                    Uri uri=clip.getItemAt(i).getUri();if(uri!=null)files.add(uri);
                }
                readJsonInbox(new ArrayList<>(files));
            }
            return;
        }
        if(request==BULK_JSON_PICK){
            if(result==RESULT_OK&&data!=null){
                LinkedHashSet<Uri> files=new LinkedHashSet<>();
                if(data.getData()!=null)files.add(data.getData());
                android.content.ClipData clip=data.getClipData();
                if(clip!=null)for(int i=0;i<clip.getItemCount();i++){
                    Uri uri=clip.getItemAt(i).getUri();if(uri!=null)files.add(uri);
                }
                confirmBulkCatalog(new ArrayList<>(files),Collections.emptyList());
            }
            return;
        }
        if(request==67){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)readPublisherDirectory(data.getData());
            return;
        }
        if(request==AI_BACKUP_PICK){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)startAiRestore(data.getData());
            return;
        }
        if(request==62){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)importExtraCatalogFile(data.getData());
            return;
        }
        if(request==63){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)importWorldCatalogInventory(data.getData());
            return;
        }
        if(request==64){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)inspectReviewInventory(data.getData());
            return;
        }
        if(request==65){
            if(result==RESULT_OK&&data!=null&&data.getData()!=null)publishReviewSummary(data.getData(),true,data.getFlags());
            else showCatalogFileMenu();
            return;
        }
        if(request!=61 || result!=RESULT_OK || data==null) return;
        LinkedHashSet<Uri> uris=new LinkedHashSet<>();
        if(data.getData()!=null)uris.add(data.getData());
        android.content.ClipData clip=data.getClipData();
        if(clip!=null)for(int i=0;i<clip.getItemCount();i++){
            Uri uri=clip.getItemAt(i).getUri();if(uri!=null)uris.add(uri);
        }
        if(uris.isEmpty())return;
        new Thread(()->{
            int number=0;
            for(Uri uri:uris){
                final int position=++number;
                try{
                    LinkedHashMap<String,String> found=readLocalFile(uri);
                    String name="Dosya "+position;
                    try(android.database.Cursor c=getContentResolver().query(uri,new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)){
                        if(c!=null && c.moveToFirst() && c.getString(0)!=null)name=c.getString(0);
                    }catch(Exception ignored){}
                    final String title="Yerel dosya: "+name;
                    runOnUiThread(()->{if(!isDestroyed()&&!isFinishing())addFolder(title,found);});
                }catch(Exception e){
                    runOnUiThread(()->Toast.makeText(this,"Dosya "+position+" okunamadı. Diğer dosyalara devam ediliyor.",Toast.LENGTH_LONG).show());
                }
            }
        }).start();
    }
    private LinkedHashMap<String,String> readLocalFile(Uri uri) throws Exception {
        try(InputStream in=getContentResolver().openInputStream(uri)){
            if(in==null)throw new IOException("Dosya açılamadı");
            BufferedInputStream buffered=new BufferedInputStream(in);buffered.mark(8);
            byte[] magic=new byte[7];int magicCount=0;while(magicCount<magic.length){int n=buffered.read(magic,magicCount,magic.length-magicCount);if(n<0)break;magicCount+=n;}buffered.reset();
            boolean isArchive=magicCount>=4&&magic[0]==80&&magic[1]==75 || magicCount>=7&&magic[0]==82&&magic[1]==97&&magic[2]==114&&magic[3]==33&&magic[4]==26&&magic[5]==7;
            LinkedHashMap<String,String> found=new LinkedHashMap<>();
            if(!isArchive){
                InputStream limited=new FilterInputStream(buffered){long count;private void check(int n)throws IOException{if(n>0&&(count+=n)>16L*1024*1024)throw new IOException("Boyut sınırı");}public int read()throws IOException{int n=super.read();if(n>=0)check(1);return n;}public int read(byte[] b,int off,int len)throws IOException{int n=super.read(b,off,len);check(n);return n;}};
                try(BufferedReader reader=new BufferedReader(new InputStreamReader(limited,StandardCharsets.UTF_8))){String raw,name="Kanal";while((raw=reader.readLine())!=null){
                    if(raw.contains("#EXT-X-"))throw new IOException("Kanal bulunamadı");
                    String line=raw.replace("\uFEFF", "").trim();
                    if(line.startsWith("#EXTINF:")){name=parseExtinf(line);}
                    else if(!line.isEmpty()&&!line.startsWith("#")){if(validStream(line))found.putIfAbsent(line,name.isEmpty()?"Kanal":name);name="Kanal";}
                }}
                if(found.isEmpty())throw new IOException("Kanal bulunamadı");return found;
            }
            byte[] bytes=bounded(buffered,16*1024*1024);
            if(bytes.length>=4 && bytes[0]==80 && bytes[1]==75){
                try(java.util.zip.ZipInputStream zip=new java.util.zip.ZipInputStream(new ByteArrayInputStream(bytes))){
                    java.util.zip.ZipEntry entry;int entries=0,total=0;
                    while((entry=zip.getNextEntry())!=null){if(++entries>1000)throw new IOException();
                        byte[] content=bounded(zip,16*1024*1024-total);total+=content.length;
                        String filename=entry.getName().toLowerCase(Locale.ROOT);
                        if(!entry.isDirectory()&&(filename.endsWith(".m3u")||filename.endsWith(".m3u8")||filename.endsWith(".txt")))parseLocal(content,found);
                        zip.closeEntry();
                    }
                }
            }else if(bytes.length>=7 && bytes[0]==82 && bytes[1]==97 && bytes[2]==114 && bytes[3]==33 && bytes[4]==26 && bytes[5]==7){
                if(bytes[6]!=0)throw new IOException("RAR5 desteklenmiyor");
                try(com.github.junrar.Archive archive=new com.github.junrar.Archive(new ByteArrayInputStream(bytes))){
                    int entries=0,total=0;
                    for(com.github.junrar.rarfile.FileHeader header:archive.getFileHeaders()){
                        if(++entries>1000)throw new IOException("Arşiv sınırı");
                        if(header.isDirectory())continue;
                        long size=header.getFullUnpackSize();
                        if(size<0 || size>16*1024*1024-total)throw new IOException("Boyut sınırı");
                        String filename=header.getFileNameString().toLowerCase(Locale.ROOT);
                        final ByteArrayOutputStream buffer=new ByteArrayOutputStream();
                        final int remaining=16*1024*1024-total;
                        OutputStream limited=new OutputStream(){
                            @Override public void write(int b)throws IOException{if(buffer.size()>=remaining)throw new IOException("Boyut sınırı");buffer.write(b);}
                            @Override public void write(byte[] b,int off,int len)throws IOException{if(len>remaining-buffer.size())throw new IOException("Boyut sınırı");buffer.write(b,off,len);}
                        };
                        archive.extractFile(header,limited);
                        total+=buffer.size();
                        if(filename.endsWith(".m3u")||filename.endsWith(".m3u8")||filename.endsWith(".txt"))parseLocal(buffer.toByteArray(),found);
                    }
                }
            }else parseLocal(bytes,found);
            if(found.isEmpty())throw new IOException("Kanal bulunamadı");
            return found;
        }
    }
    private void chooseScanMode(){
        syncWorldTvFoldersIfNeeded();
        StringBuilder labels=new StringBuilder();
        long count=0;int lists=0;boolean transferredOnly=true;
        for(String id:selected){
            Map<String,String> entries=saved.get(id);
            if(entries==null)continue;
            count+=entries.size();lists++;
            if(!id.startsWith(WORLD_TV_FOLDER_PREFIX)&&!id.startsWith(BULK_WORLD_PREFIX)&&!id.startsWith(AI_REVIEWED_M3U_PREFIX))transferredOnly=false;
            if(lists<=5)labels.append("\n• ").append(id).append(" (").append(entries.size()).append(")");
        }
        if(lists>5)labels.append("\n+ ").append(lists-5).append(" liste");
        String message="Yalnızca erişim ve test izniniz olan, yaşa uygun yayınları tarayın.\n\nSeçili liste: "+lists+" | Kanal: "+count+labels+
            "\n\nYeni listeyle başlat: eski bekleyen kuyruk arşivlenir, seçili liste sıfırdan taranır. Devam et: mevcut kuyruğu kaldığı yerden sürdürür.";
        android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this)
            .setTitle("Tarama seçimi").setMessage(message).setNegativeButton("İptal",null)
            .setNeutralButton("Bekleyene devam et",(d,w)->startScan(true));
        final boolean singleTransferResult=lists>0&&transferredOnly;
        if(lists>0)dialog.setPositiveButton("Yeni listeyle başlat",(d,w)->{
            if(singleTransferResult)startScan(false,true,true);
            else startScan(false,true);
        });
        dialog.show();
    }
    private void startScan(){startScan(false);}
    private void startScan(boolean resumeOnly){startScan(resumeOnly,false);}
    private void startScan(boolean resumeOnly,boolean fresh){startScan(resumeOnly,fresh,false);}
    private void startScan(boolean resumeOnly,boolean fresh,boolean mergeSingleOutput){
        if(preparingScan){result.setText("Liste hazırlanıyor; lütfen bekleyin.");return;}
        if(!visible){status.setText("Taramayı başlatmak için uygulamayı açın.");return;}
        if(!storageOK){result.setText("Kayıtlar okunamadı.");return;}
        ArrayList<Map<String,String>> sources=new ArrayList<>();if(!resumeOnly)for(String id:selected)if(saved.containsKey(id))sources.add(saved.get(id));
        if(!resumeOnly&&sources.isEmpty()){result.setText("Önce taranacak listeyi seçin veya bekleyen taramaya devam edin.");return;}
        preparingScan=true;result.setText("Tarama kuyruğu hazırlanıyor...");
        if(!sources.isEmpty())synchronized(ScanService.QUEUE_LOCK){ScanService.queueBuilders++;}
        new Thread(()->{
            int count=0,invalid=0;String error=null;File temp=null;
            try{
                if(!sources.isEmpty()){
                    temp=File.createTempFile("scan_build_",".part",getFilesDir());
                    HashSet<String> seen=new HashSet<>();
                    try(FileOutputStream stream=new FileOutputStream(temp);BufferedWriter out=new BufferedWriter(new OutputStreamWriter(stream,StandardCharsets.UTF_8),32768)){
                        out.write("#EXTM3U\n");
                        for(Map<String,String> source:sources)for(Map.Entry<String,String> e:source.entrySet()){
                            String url=e.getKey().trim();if(!validStream(url)){invalid++;continue;}if(!seen.add(url))continue;
                            if(++count>MAX_SCAN_CHANNELS)throw new IOException("En fazla 50.000 kanal seçin.");
                            out.write(extinfLine(e.getValue()));out.write('\n');out.write(url);out.write('\n');
                        }
                        if(count==0)throw new IOException("Geçerli kanal yok.");
                        out.flush();stream.getFD().sync();
                    }
                    synchronized(ScanService.QUEUE_LOCK){
                        File ready=new File(getFilesDir(),(fresh?"scan_new_":"scan_wait_")+System.currentTimeMillis()+"_"+(mergeSingleOutput?"merge_":"")+UUID.randomUUID()+".m3u");
                        if(!temp.renameTo(ready))throw new IOException("Kuyruk dosyası kaydedilemedi.");
                        temp=null;
                    }
                }else{
                    try(ScanStore scanStore=new ScanStore(this)){
                        if(!scanStore.hasPending()&&ScanService.waitingFiles(this).length==0&&ScanService.freshFiles(this).length==0)throw new IOException("Önce yayın listesi seçin.");
                    }
                }
            }catch(Exception e){error=e.getMessage()==null?"Liste hazırlanamadı.":e.getMessage();}
            finally{if(temp!=null)temp.delete();if(!sources.isEmpty())synchronized(ScanService.QUEUE_LOCK){ScanService.queueBuilders--;}}
            final String failure=error;final int accepted=count,rejected=invalid;
            runOnUiThread(()->{
                preparingScan=false;if(isDestroyed()||isFinishing())return;
                if(failure!=null){result.setText(failure);return;}
                if(!visible){result.setText("Liste kuyruğa kaydedildi; uygulamayı açıp taramayı başlatın.");return;}
                result.setText(accepted>0?"Kuyruğa hazır: "+accepted+" | Geçersiz: "+rejected:"Bekleyen tarama veya kayıt işlemi devam ettiriliyor.");
                try{Intent i=new Intent(this,ScanService.class).setAction(ScanService.START);if(android.os.Build.VERSION.SDK_INT>=26)startForegroundService(i);else startService(i);}
                catch(Exception e){result.append("\nServis başlatılamadı; bekleyen kuyruk korundu.");}
            });
        },"DilekciQueuePrepare").start();
    }
    private void exportLastScan(){
        if(ScanService.running||preparingScan){Toast.makeText(this,"Önce taramayı durdurun.",Toast.LENGTH_LONG).show();return;}
        String[] modes={"Son tarama listesi (tam liste)","Son tarama: tamamlanan kanallar","Son tarama: sıkı testi geçen kanallar","Son tarama: sistem hatalı kanallar","Kayıtlı listelerden seç","Mevcut seçilen listeler","Tüm kayıtlı listeler"};
        new android.app.AlertDialog.Builder(this).setTitle("M3U DIŞA AKTAR — Liste seçimi")
            .setItems(modes,(d,i)->{
                if(i==4){chooseExportFolders();return;}
                if(i>=5){exportFolders(i==5?new LinkedHashSet<>(selected):new LinkedHashSet<>(saved.keySet()),modes[i]);return;}
                loadExportScan(i,modes[i]);
            }).setNegativeButton("İptal",null).show();
    }
    private void chooseExportFolders(){
        if(!storageOK||saved.isEmpty()){Toast.makeText(this,"Kayıtlı liste yok veya okunamadı.",Toast.LENGTH_LONG).show();return;}
        ArrayList<String> ids=new ArrayList<>(saved.keySet());
        java.text.Collator order=java.text.Collator.getInstance(new Locale("tr","TR"));
        ids.sort((a,b)->order.compare(a,b));
        String[] labels=new String[ids.size()];boolean[] checks=new boolean[ids.size()];
        for(int i=0;i<ids.size();i++)labels[i]=ids.get(i)+" ("+saved.get(ids.get(i)).size()+")";
        LinearLayout panel=new LinearLayout(this);panel.setOrientation(LinearLayout.VERTICAL);
        ListView choices=new ListView(this);choices.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        choices.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_list_item_multiple_choice,labels));
        choices.setOnItemClickListener((parent,view,pos,id)->checks[pos]=choices.isItemChecked(pos));
        panel.addView(choices,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout actions=new LinearLayout(this);actions.setOrientation(LinearLayout.HORIZONTAL);
        Button cancel=new Button(this),removeButton=new Button(this),saveButton=new Button(this);
        cancel.setText("İPTAL");removeButton.setText("SEÇİLENLERİ SİL");saveButton.setText("KAYDET");
        for(Button button:new Button[]{cancel,removeButton,saveButton}){
            button.setTextSize(12);button.setFocusable(true);actions.addView(button,new LinearLayout.LayoutParams(0,dp(48),1));
        }
        panel.addView(actions,new LinearLayout.LayoutParams(-1,-2));
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("Kayıtlı listelerden seç").setView(panel).create();
        cancel.setOnClickListener(v->dialog.dismiss());
        removeButton.setOnClickListener(v->{
            Set<String> remove=new LinkedHashSet<>();for(int i=0;i<ids.size();i++)if(checks[i])remove.add(ids.get(i));
            if(remove.isEmpty()){Toast.makeText(this,"Önce liste seçin.",Toast.LENGTH_SHORT).show();return;}
            confirmDelete(remove,()->{dialog.dismiss();chooseExportFolders();});
        });
        saveButton.setOnClickListener(v->{
            Set<String> chosen=new LinkedHashSet<>();for(int i=0;i<ids.size();i++)if(checks[i])chosen.add(ids.get(i));
            if(chosen.isEmpty()){Toast.makeText(this,"Önce liste seçin.",Toast.LENGTH_SHORT).show();return;}
            dialog.dismiss();exportFolders(chosen,"Seçilen listeler ("+chosen.size()+")");
        });
        dialog.show();if(dialog.getWindow()!=null)dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*.88f),(int)(getResources().getDisplayMetrics().heightPixels*.82f));
        choices.requestFocus();
    }
    private void exportFolders(Set<String> ids,String title){
        if(!storageOK){Toast.makeText(this,"Kayıtlar okunamadı.",Toast.LENGTH_LONG).show();return;}
        if(ScanService.running||preparingScan)return;
        ArrayList<Map<String,String>> sources=new ArrayList<>();
        for(String id:ids){Map<String,String> entries=saved.get(id);if(entries!=null)sources.add(entries);}
        preparingScan=true;
        new Thread(()->{
            LinkedHashMap<String,String> channels=new LinkedHashMap<>();String failure=null;
            try{for(Map<String,String> entries:sources)for(Map.Entry<String,String> e:entries.entrySet()){
                if(validStream(e.getKey()))channels.putIfAbsent(e.getKey(),e.getValue());
                if(channels.size()>MAX_SCAN_CHANNELS)throw new IOException("Kanal sınırı");
            }}catch(Exception e){failure="En fazla 50.000 kanal dışa aktarılabilir veya liste okunamadı.";}
            final String error=failure;runOnUiThread(()->{preparingScan=false;if(isDestroyed()||isFinishing())return;if(error!=null){Toast.makeText(this,error,Toast.LENGTH_LONG).show();return;}confirmExport(channels,title,"LISTE");});
        }).start();
    }
    private void loadExportScan(int mode,String title){
        if(ScanService.running||preparingScan)return;
        preparingScan=true;
        new Thread(()->{
            LinkedHashMap<String,String> channels=new LinkedHashMap<>();String failure=null;
            try{
                if(mode==0){
                    try(ScanStore store=new ScanStore(this);android.database.Cursor c=store.allChannels()){
                        while(c.moveToNext())if(validStream(c.getString(0)))channels.putIfAbsent(c.getString(0),c.getString(1));
                    }
                    if(channels.isEmpty()){
                    android.util.AtomicFile source=new android.util.AtomicFile(new File(getFilesDir(),"scan_queue.m3u"));
                    try(BufferedReader in=new BufferedReader(new InputStreamReader(source.openRead(),StandardCharsets.UTF_8))){
                        if(!"#EXTM3U".equals(in.readLine()))throw new IOException("Liste biçimi");
                        String name,url;while((name=in.readLine())!=null){url=in.readLine();if(!name.startsWith("#EXTINF:")||!validStream(url))throw new IOException("Liste biçimi");channels.putIfAbsent(url,parseExtinf(name));if(channels.size()>MAX_SCAN_CHANNELS)throw new IOException("Kanal sınırı");}
                    }
                    }
                }else try(ScanStore store=new ScanStore(this);android.database.Cursor c=store.results()){
                    while(c.moveToNext()){
                        String outcome=c.getString(3),url=c.getString(1),name=c.getString(2);
                        if(!validStream(url))continue;
                        if(mode==1||(mode==2&&"strict_ok".equals(outcome)&&c.getInt(5)>=720&&c.getInt(4)>0)||(mode==3&&"system_deferred".equals(outcome)))channels.putIfAbsent(url,name);
                    }
                }
            }catch(Exception e){failure="Liste okunamadı. Mevcut kayıtlar değiştirilmedi.";}
            final String error=failure;runOnUiThread(()->{preparingScan=false;if(isDestroyed()||isFinishing())return;if(error!=null){Toast.makeText(this,error,Toast.LENGTH_LONG).show();return;}confirmExport(channels,title,mode==0?"SON_TARAMA":mode==1?"TAMAMLANAN":mode==2?"BASARILI_SIKI_TEST":"SISTEM_HATASI");});
        }).start();
    }
    private void confirmExport(LinkedHashMap<String,String> channels,String title,String tag){
        if(channels.isEmpty()){Toast.makeText(this,"Bu seçimde kanal yok.",Toast.LENGTH_LONG).show();return;}
        if(channels.size()>MAX_SCAN_CHANNELS){Toast.makeText(this,"En fazla 50.000 kanal dışa aktarılabilir.",Toast.LENGTH_LONG).show();return;}
        new android.app.AlertDialog.Builder(this).setTitle(title)
            .setMessage("Kanal: "+channels.size()+" (benzersiz adres)\nYalnızca dışa aktarma ve erişim izniniz olan yayınlar için kullanın. Dosya özel yayın adresleri içerebilir; paylaşmayın.")
            .setNegativeButton("İptal",null).setPositiveButton("Kaydet",(d,w)->writeExport(channels,tag)).show();
    }
    private void writeExport(LinkedHashMap<String,String> channels,String tag){
        if(ScanService.running||preparingScan)return;
        if(android.os.Build.VERSION.SDK_INT<29){Toast.makeText(this,"Bu özellik Android 10 ve üzeri içindir.",Toast.LENGTH_LONG).show();return;}
        preparingScan=true;
        new Thread(()->{
            Uri dest=null;String message;
            try{
                String filename="DILEKCI_"+tag+"_"+System.currentTimeMillis()+".m3u";
                android.content.ContentValues values=new android.content.ContentValues();
                values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,filename);
                values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"audio/x-mpegurl");
                values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS);
                values.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
                dest=getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
                if(dest==null)throw new IOException();
                try(OutputStream stream=getContentResolver().openOutputStream(dest,"w")){
                    if(stream==null)throw new IOException();
                    try(BufferedWriter out=new BufferedWriter(new OutputStreamWriter(stream,StandardCharsets.UTF_8))){
                        out.write("#EXTM3U\n");
                        for(Map.Entry<String,String> e:channels.entrySet()){
                            out.write(extinfLine(e.getValue())+"\n"+e.getKey()+"\n");
                        }
                    }
                }
                android.content.ContentValues ready=new android.content.ContentValues();ready.put(android.provider.MediaStore.MediaColumns.IS_PENDING,0);
                if(getContentResolver().update(dest,ready,null,null)!=1)throw new IOException();
                message="İndirilenler: "+filename+" | Kanal: "+channels.size();
            }catch(Exception e){if(dest!=null)try{getContentResolver().delete(dest,null,null);}catch(Exception ignored){}message="Liste dışa aktarılamadı. Mevcut kayıtlar değiştirilmedi.";}
            final String report=message;runOnUiThread(()->{preparingScan=false;if(!isDestroyed()&&!isFinishing()){renderFolders();result.append("\n"+report);new android.app.AlertDialog.Builder(this).setTitle("M3U dışa aktarma").setMessage(report).setPositiveButton("Kapat",null).show();}});
        }).start();
    }

    private void chooseStopMode(){
        new android.app.AlertDialog.Builder(this).setTitle("Tarama yönetimi")
            .setItems(new String[]{"Duraklat (sonra devam et)","Eski kuyruğu iptal et"},(d,w)->{
                if(w==0){stopScan();return;}
                if(preparingScan){Toast.makeText(this,"Liste hazırlanıyor; lütfen bekleyin.",Toast.LENGTH_LONG).show();return;}
                new android.app.AlertDialog.Builder(this).setTitle("Eski kuyruk iptal edilsin mi?")
                    .setMessage("Taranmış sonuçlar arşivlenir. Bekleyen iş artık otomatik başlamaz. Kayıtlı listeler ve dışa aktarılan dosyalar silinmez.")
                    .setNegativeButton("Vazgeç",null)
                    .setPositiveButton("Kuyruğu iptal et",(confirm,which)->{
                        try{startService(new Intent(this,ScanService.class).setAction(ScanService.CANCEL));}
                        catch(Exception e){Toast.makeText(this,"İptal işlemi başlatılamadı.",Toast.LENGTH_LONG).show();}
                    }).show();
            }).setNegativeButton("Kapat",null).show();
    }
    private void stopScan(){
        if(ScanService.running)startService(new Intent(this,ScanService.class).setAction(ScanService.STOP));
        else status.setText("Aktif tarama yok.");
    }
    private final Runnable refresh=new Runnable(){public void run(){if(!visible)return;String next=ScanService.status;if(!android.text.TextUtils.equals(status.getText(),next))status.setText(next);timer.postDelayed(this,1000);}};
    @Override protected void onStart(){super.onStart();visible=true;if(preview.getHolder().getSurface().isValid())ScanService.setPreview(preview.getHolder().getSurface());timer.post(refresh);}
    @Override protected void onResume(){
        super.onResume();
        worldTvResumed=true;
        syncWorldTvFoldersIfNeeded();
        resumeWorldTvTransfer();
    }
    @Override protected void onPause(){
        worldTvResumed=false;
        super.onPause();
    }
    @Override protected void onSaveInstanceState(Bundle state){
        state.putBoolean(WORLD_TV_HANDLED_STATE,worldTvHandled);
        super.onSaveInstanceState(state);
    }
    @Override protected void onStop(){visible=false;timer.removeCallbacks(refresh);ScanService.setPreview(null);super.onStop();}

    private String normalize(String value) {
        return Normalizer.normalize(value.toLowerCase(new Locale("tr","TR")), Normalizer.Form.NFD)
            .replaceAll("\\p{M}", "").replace('ı','i');
    }
    private JSONArray catalog(String name) throws Exception {
        URL url = new URL("https://iptv-org.github.io/api/" + name + ".json");
        HttpsURLConnection c = (HttpsURLConnection) url.openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false); c.setUseCaches(false);
        try {
            if(c.getResponseCode()!=200) throw new IOException("Katalog HTTP hatası: "+c.getResponseCode()+"");
            try(InputStream in=c.getInputStream(); ByteArrayOutputStream out=new ByteArrayOutputStream()) {
                byte[] buf=new byte[8192]; int n;
                while((n=in.read(buf))!=-1) {
                    if(out.size()+n>32*1024*1024) throw new IOException("Katalog boyutu sınırı");
                    out.write(buf,0,n);
                }
                return new JSONArray(new String(out.toByteArray(),StandardCharsets.UTF_8));
            }
        } finally { c.disconnect(); }
    }
    private final LinkedHashMap<String,LinkedHashMap<String,String>> saved=new LinkedHashMap<>();
    private final LinkedHashSet<String> selected=new LinkedHashSet<>();
    private boolean storageOK=true;
    private void syncWorldTvFoldersIfNeeded(){
        if(preparingScan||seenFolderRevision==folderRevision)return;
        long previous=seenFolderRevision;
        if(refreshWorldTvFoldersFromDisk()){
            if(previous<lastWorldTvFolderRevision&&lastWorldTvFolderId!=null&&saved.containsKey(lastWorldTvFolderId)){
                selected.clear();selected.add(lastWorldTvFolderId);
            }
            renderFolders();
        }
    }
    private boolean refreshWorldTvFoldersFromDisk(){
        if(!storageOK)return false;
        LinkedHashMap<String,LinkedHashMap<String,String>> backup=new LinkedHashMap<>(saved);
        saved.clear();
        loadFolders();
        if(!storageOK){
            saved.clear();saved.putAll(backup);
            return false;
        }
        selected.retainAll(saved.keySet());
        return true;
    }
    private static LinkedHashMap<String,LinkedHashMap<String,String>> readFolderStorage(android.content.Context context)throws IOException{
        android.util.AtomicFile file=new android.util.AtomicFile(new File(context.getFilesDir(),"folders75.json"));
        LinkedHashMap<String,LinkedHashMap<String,String>> loaded=new LinkedHashMap<>();
        if(!file.getBaseFile().exists()&&!new File(context.getFilesDir(),"folders75.json.bak").exists())return loaded;
        try(FileInputStream in=file.openRead();android.util.JsonReader reader=new android.util.JsonReader(new InputStreamReader(in,StandardCharsets.UTF_8))){
            if(in.getChannel().size()>64L*1024*1024)throw new IOException("Boyut sınırı");
            reader.beginObject();while(reader.hasNext()){
                String id=reader.nextName();LinkedHashMap<String,String> entries=new LinkedHashMap<>();
                reader.beginObject();while(reader.hasNext()){String url=reader.nextName();entries.put(url,reader.nextString());}reader.endObject();loaded.put(id,entries);
            }reader.endObject();if(reader.peek()!=android.util.JsonToken.END_DOCUMENT)throw new IOException("Liste biçimi");
        }
        return loaded;
    }
    private static boolean writeFolderStorage(android.content.Context context,LinkedHashMap<String,LinkedHashMap<String,String>> folders){
        android.util.AtomicFile file=new android.util.AtomicFile(new File(context.getFilesDir(),"folders75.json"));FileOutputStream out=null;
        try{
            out=file.startWrite();final FileOutputStream target=out;
            OutputStream limited=new OutputStream(){long count;public void write(int b)throws IOException{if(++count>64L*1024*1024)throw new IOException("Boyut sınırı");target.write(b);}public void write(byte[] b,int off,int len)throws IOException{if(count+len>64L*1024*1024)throw new IOException("Boyut sınırı");target.write(b,off,len);count+=len;}public void flush()throws IOException{target.flush();}};
            android.util.JsonWriter writer=new android.util.JsonWriter(new BufferedWriter(new OutputStreamWriter(limited,StandardCharsets.UTF_8)));
            writer.beginObject();for(Map.Entry<String,LinkedHashMap<String,String>> folder:folders.entrySet()){
                writer.name(folder.getKey()).beginObject();for(Map.Entry<String,String> e:folder.getValue().entrySet())writer.name(e.getKey()).value(e.getValue());writer.endObject();
            }writer.endObject();writer.flush();file.finishWrite(out);
            return true;
        }catch(Exception e){if(out!=null)file.failWrite(out);return false;}
    }
    private void loadFolders(){
        synchronized(FOLDER_STORAGE_LOCK){
            try{
                saved.putAll(readFolderStorage(this));
                seenFolderRevision=folderRevision;
            }catch(Exception e){storageOK=false;result.setText("Klasör dosyası okunamadı; üzerine yazılmayacak.");}
        }
    }
    private boolean persist(){
        synchronized(FOLDER_STORAGE_LOCK){
            if(!storageOK||seenFolderRevision!=folderRevision)return false;
            if(!writeFolderStorage(this,saved))return false;
            seenFolderRevision=++folderRevision;
            return true;
        }
    }
    private void addFolder(String title,LinkedHashMap<String,String> entries){
        addFolderOwned(title,new LinkedHashMap<>(entries));
    }
    private void addFolderOwned(String title,LinkedHashMap<String,String> entries){
        if(entries.isEmpty()){result.setText("Uygun yayın bulunamadı.");return;}
        String id=title+" - "+new java.text.SimpleDateFormat("dd.MM HH:mm:ss",Locale.ROOT).format(new Date())+" - "+UUID.randomUUID().toString().substring(0,8);
        saved.put(id,entries); if(!persist()){saved.remove(id);result.setText("Klasör kaydedilemedi.");return;} selected.clear();selected.add(id);renderFolders();
    }
    private void renderFolders(){
        if(!storageOK)return;
        selected.retainAll(saved.keySet());
        long totalChannels=0, selectedChannels=0;
        for(Map.Entry<String,LinkedHashMap<String,String>> folder:saved.entrySet()){
            int count=folder.getValue().size();
            totalChannels+=count;
            if(selected.contains(folder.getKey()))selectedChannels+=count;
        }
        result.setText("Toplam kanal: "+totalChannels+" | Seçilen kanal: "+selectedChannels+"\nKlasör: "+saved.size()+" | Liste seçimi: ÜLKELER VE KANALLAR");
    }
    private void mergeFolders(){
        if(preparingScan){result.setText("Liste hazırlanıyor; lütfen bekleyin.");return;}
        if(!storageOK){result.setText("Kayıtlar okunamadı.");return;}
        ArrayList<Map<String,String>> sources=new ArrayList<>();
        for(String id:selected){Map<String,String> entries=saved.get(id);if(entries!=null)sources.add(entries);}
        if(sources.size()<2){result.setText("En az iki klasör seçin.");return;}
        new android.app.AlertDialog.Builder(this).setTitle("Çoklu liste birleştirme")
            .setMessage(sources.size()+" liste seçildi. Orijinal listeler korunur. Yalnızca erişim ve test izniniz olan, yaşa uygun yayınları tarayın. Eski bekleyen kuyruk arşivlenir. Seçili listeler tek tarama olur; aynı adres tekrar taranmaz. Tamamlandığında yalnızca bir ortak sonuç M3U dosyası oluşturulur (başarılı kanal varsa).")
            .setNegativeButton("İptal",null)
            .setNeutralButton("Yeni liste kaydet",(d,w)->mergeAndSave(sources))
            .setPositiveButton("Birleştir ve tara",(d,w)->startScan(false,true,true)).show();
    }
    private void mergeAndSave(ArrayList<Map<String,String>> sources){
        if(ScanService.running||preparingScan){Toast.makeText(this,"Yeni kayıt oluşturmak için taramanın durmasını bekleyin; tarama kuyruğuna ekleme kullanılabilir.",Toast.LENGTH_LONG).show();return;}
        preparingScan=true;result.setText("Listeler birleştiriliyor...");
        new Thread(()->{
            LinkedHashMap<String,String> combined=new LinkedHashMap<>();
            String failure=null;
            try{
                for(Map<String,String> source:sources)for(Map.Entry<String,String> e:source.entrySet()){
                    combined.put(e.getKey(),e.getValue());
                    if(combined.size()>MAX_SCAN_CHANNELS)throw new IOException("En fazla 50.000 kanal birleştirilebilir.");
                }
            }catch(Exception e){failure=e.getMessage()==null?"Listeler birleştirilemedi.":e.getMessage();}
            final String error=failure;
            runOnUiThread(()->{
                preparingScan=false;if(isDestroyed()||isFinishing())return;
                if(error!=null){result.setText(error);return;}
                addFolderOwned("Birleştirilmiş liste",combined);
            });
        }).start();
    }
    private void deleteFolders(){
        if(selected.isEmpty())return; confirmDelete(new LinkedHashSet<>(selected),null);
    }
    private void confirmDelete(Set<String> ids,Runnable after){
        if(ScanService.running||preparingScan){result.setText("Önce taramayı durdurun.");return;}
        if(ids.isEmpty()){Toast.makeText(this,"Silinecek liste seçin.",Toast.LENGTH_SHORT).show();return;}
        new android.app.AlertDialog.Builder(this).setTitle("Seçilen klasörler silinsin mi?").setMessage("Dışa aktarılan M3U dosyaları silinmez.").setNegativeButton("İptal",null).setPositiveButton("Sil",(d,w)->{LinkedHashMap<String,LinkedHashMap<String,String>> backup=new LinkedHashMap<>(saved);for(String id:ids)saved.remove(id);if(!persist()){saved.clear();saved.putAll(backup);result.setText("Silme kaydedilemedi.");return;}selected.removeAll(ids);renderFolders();if(after!=null)after.run();}).show();
    }
    // PocketPal connection: one saved address/key pair, editable in AI settings.
    // The old endpoint remains the initial default for existing FINAL 166 installations.
    private static final String AI_DEFAULT_BASE="http://192.168.1.102:8080";
    private static final String AI_LOCAL_HTTP_HOST="pocketpal-local.invalid";
    private static final String AI_ALIAS="pocketpal_api_v10";
    private static final class AiConnection {
        final String base,key;
        AiConnection(String base,String key){this.base=base;this.key=key;}
    }
    private volatile AiConnection aiConnection=new AiConnection(AI_DEFAULT_BASE,"");
    private boolean aiConnectionTestBusy=false;
    private android.content.SharedPreferences aiPrefs(){return getSharedPreferences("pocketpal_settings_v10",MODE_PRIVATE);}

    // Accept canonical private IPv4 addresses only. Reject DNS names, public IPs,
    // userinfo, query/fragment, invalid ports and non-PocketPal paths.
    private static byte[] aiLocalIp(String host) throws IOException {
        if(host==null||!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}"))throw new IOException("Yerel IP gerekli.");
        String[] parts=host.split("\\.");
        int[] nums=new int[4];byte[] ip=new byte[4];
        for(int i=0;i<4;i++){
            nums[i]=Integer.parseInt(parts[i]);
            if(nums[i]>255||!Integer.toString(nums[i]).equals(parts[i]))throw new IOException("IP geçersiz.");
            ip[i]=(byte)nums[i];
        }
        if(!(nums[0]==10||nums[0]==192&&nums[1]==168||nums[0]==172&&nums[1]>=16&&nums[1]<=31||
            nums[0]==127&&nums[1]==0&&nums[2]==0&&nums[3]==1))throw new IOException("Yalnızca yerel IP kabul edilir.");
        return ip;
    }
    private static String normalizeAiBase(String value){
        try{
            String input=value.trim();
            if(input.isEmpty())return null;
            if(!input.contains("://"))input="http://"+input;
            java.net.URI uri=new java.net.URI(input);
            String scheme=uri.getScheme(),host=uri.getHost(),path=uri.getRawPath();
            if(!"http".equals(scheme)&&!"https".equals(scheme))return null;
            aiLocalIp(host);
            if(uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||
                !(path==null||path.isEmpty()||path.equals("/")||path.equals("/v1")||path.equals("/v1/")||path.equals("/v1/chat/completions")))return null;
            int port=uri.getPort();
            if(port<1||port>65535)return null;
            return scheme+"://"+host+":"+port;
        }catch(Exception e){return null;}
    }
    private static boolean validAiKey(String key){
        if(key==null||key.isEmpty()||key.length()>512)return false;
        for(int i=0;i<key.length();i++)if(key.charAt(i)<33||key.charAt(i)>126)return false;
        return true;
    }
    private javax.crypto.SecretKey aiStorageKey(boolean create) throws Exception {
        java.security.KeyStore ks=java.security.KeyStore.getInstance("AndroidKeyStore");ks.load(null);
        java.security.Key existing=ks.getKey(AI_ALIAS,null);
        if(existing instanceof javax.crypto.SecretKey)return (javax.crypto.SecretKey)existing;
        if(!create)throw new IOException("Anahtar bulunamadı");
        javax.crypto.KeyGenerator gen=javax.crypto.KeyGenerator.getInstance("AES","AndroidKeyStore");
        gen.init(new android.security.keystore.KeyGenParameterSpec.Builder(AI_ALIAS,
            android.security.keystore.KeyProperties.PURPOSE_ENCRYPT|android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).build());
        return gen.generateKey();
    }
    private void loadAiSettings(){
        String base=AI_DEFAULT_BASE;
        try{
            String stored=aiPrefs().getString("base",AI_DEFAULT_BASE);
            if(stored.isEmpty()){aiConnection=new AiConnection("","");return;}
            base=normalizeAiBase(stored);
            if(base==null){aiConnection=new AiConnection("","");return;}
            String encrypted=aiPrefs().getString("secret","");
            if(encrypted.isEmpty()){aiConnection=new AiConnection(base,"");return;}
            int version=aiPrefs().getInt("secret_format",1);
            if(version!=2&&(version!=1||!AI_DEFAULT_BASE.equals(base)))throw new IOException("Eski anahtar adresi geçersiz.");
            javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE,aiStorageKey(false),new javax.crypto.spec.GCMParameterSpec(128,android.util.Base64.decode(aiPrefs().getString("iv",""),android.util.Base64.NO_WRAP)));
            if(version==2)cipher.updateAAD(base.getBytes(StandardCharsets.UTF_8));
            String key=new String(cipher.doFinal(android.util.Base64.decode(encrypted,android.util.Base64.NO_WRAP)),StandardCharsets.UTF_8);
            if(!validAiKey(key))throw new IOException("Anahtar geçersiz.");
            aiConnection=new AiConnection(base,key);
            // Keep old records readable without rewriting on startup.
            // The next explicit save uses address-bound encryption.
        }catch(Exception e){
            aiConnection=new AiConnection(base==null?"":base,"");
            Toast.makeText(this,"AI anahtarı okunamadı; yeniden girin.",Toast.LENGTH_LONG).show();
        }
    }
    private boolean saveAiSettings(AiConnection connection){
        try{
            if(!connection.base.equals(normalizeAiBase(connection.base))||!validAiKey(connection.key))return false;
            javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,aiStorageKey(true));
            cipher.updateAAD(connection.base.getBytes(StandardCharsets.UTF_8));
            String encrypted=android.util.Base64.encodeToString(cipher.doFinal(connection.key.getBytes(StandardCharsets.UTF_8)),android.util.Base64.NO_WRAP);
            return aiPrefs().edit().putString("base",connection.base).putString("secret",encrypted)
                .putString("iv",android.util.Base64.encodeToString(cipher.getIV(),android.util.Base64.NO_WRAP))
                .putInt("secret_format",2).commit();
        }catch(Exception e){return false;}
    }
    private void clearAiConnection(boolean keepAddress){
        String base=keepAddress?aiConnection.base:"";
        if(aiPrefs().edit().remove("secret").remove("iv").remove("secret_format").putString("base",base).commit()){
            aiConnection=new AiConnection(base,"");
            result.setText(keepAddress?"Normal arama etkin. AI anahtarı silindi.":"AI adresi ve anahtarı silindi.");
        }else result.setText("AI ayarı silinemedi.");
    }
    private void confirmClearAiConnection(boolean keepAddress){
        new android.app.AlertDialog.Builder(this).setTitle(keepAddress?"API anahtarını sil":"AI bağlantısını sil")
            .setMessage(keepAddress?"Sunucu adresi korunur, yalnızca AI anahtarı kaldırılır.":"Yalnızca kayıtlı AI adresi ve anahtarı kaldırılır. Kanal ve tarama kayıtları korunur.")
            .setNegativeButton("İptal",null).setPositiveButton("Sil",(d,w)->clearAiConnection(keepAddress)).show();
    }
    // AI-only encrypted portable backup. Never reads or alters scan/list files.
    private static final int AI_BACKUP_PICK=66,AI_BACKUP_LIMIT=4096;
    private static final String AI_BACKUP_PATH=android.os.Environment.DIRECTORY_DOWNLOADS+"/Dilekci_Scanner_AI_Yedekler/";
    private static final String AI_BACKUP_PREFIX="Dilekci_Scanner_AI_";
    private static final String AI_BACKUP_SUFFIX=".dsaibackup";
    private static final byte[] AI_BACKUP_MAGIC="DSAIBAK1".getBytes(StandardCharsets.US_ASCII);
    private boolean aiBackupBusy=false;

    private static boolean validAiBackupConnection(AiConnection connection){
        return connection!=null&&connection.base!=null&&connection.base.equals(normalizeAiBase(connection.base))&&validAiKey(connection.key);
    }
    // DSAIBAK1 | random 16-byte salt | random 12-byte IV | GCM ciphertext + tag.
    // Header is authenticated; v1 fixes the KDF cost and the payload schema.
    private static javax.crypto.spec.SecretKeySpec aiBackupKey(char[] password,byte[] salt) throws Exception {
        javax.crypto.spec.PBEKeySpec spec=new javax.crypto.spec.PBEKeySpec(password,salt,600000,256);
        byte[] raw=null;
        try{
            raw=javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return new javax.crypto.spec.SecretKeySpec(raw,"AES");
        }finally{spec.clearPassword();if(raw!=null)Arrays.fill(raw,(byte)0);}
    }
    private static byte[] encryptAiBackup(AiConnection connection,char[] password) throws Exception {
        if(!validAiBackupConnection(connection)||password==null||password.length<12||password.length>128)throw new IOException("Geçersiz ayar.");
        byte[] salt=new byte[16],iv=new byte[12],header=new byte[36];
        java.security.SecureRandom random=new java.security.SecureRandom();random.nextBytes(salt);random.nextBytes(iv);
        System.arraycopy(AI_BACKUP_MAGIC,0,header,0,8);System.arraycopy(salt,0,header,8,16);System.arraycopy(iv,0,header,24,12);
        ByteArrayOutputStream payload=new ByteArrayOutputStream();
        try(DataOutputStream data=new DataOutputStream(payload)){
            data.writeUTF(connection.base);
            data.writeUTF(connection.key);
        }
        byte[] plain=payload.toByteArray();
        try{
            javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,aiBackupKey(password,salt),new javax.crypto.spec.GCMParameterSpec(128,iv));
            cipher.updateAAD(header);
            byte[] encrypted=cipher.doFinal(plain);
            byte[] file=Arrays.copyOf(header,header.length+encrypted.length);
            System.arraycopy(encrypted,0,file,header.length,encrypted.length);
            if(file.length>AI_BACKUP_LIMIT)throw new IOException("Yedek boyutu geçersiz.");
            return file;
        }finally{Arrays.fill(plain,(byte)0);}
    }
    private static AiConnection decryptAiBackup(byte[] file,char[] password) throws Exception {
        if(file==null||file.length<56||file.length>AI_BACKUP_LIMIT||password==null||password.length<12||password.length>128||
                !Arrays.equals(AI_BACKUP_MAGIC,Arrays.copyOf(file,8)))throw new IOException("Yedek biçimi geçersiz.");
        byte[] header=Arrays.copyOf(file,36),salt=Arrays.copyOfRange(file,8,24),iv=Arrays.copyOfRange(file,24,36);
        javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE,aiBackupKey(password,salt),new javax.crypto.spec.GCMParameterSpec(128,iv));
        cipher.updateAAD(header);
        byte[] plain=cipher.doFinal(file,36,file.length-36);
        try(DataInputStream data=new DataInputStream(new ByteArrayInputStream(plain))){
            AiConnection restored=new AiConnection(data.readUTF(),data.readUTF());
            if(data.read()!=-1||!validAiBackupConnection(restored))throw new IOException("Yedek içeriği geçersiz.");
            return restored;
        }finally{Arrays.fill(plain,(byte)0);}
    }
    private boolean aiBackupAvailable(){
        if(android.os.Build.VERSION.SDK_INT<29){
            Toast.makeText(this,"AI cihaz yedeği için Android 10 veya sonrası gerekli.",Toast.LENGTH_LONG).show();return false;
        }
        if(aiBackupBusy||aiConnectionTestBusy){
            Toast.makeText(this,"AI işlemi devam ediyor. Lütfen bekleyin.",Toast.LENGTH_SHORT).show();return false;
        }
        return true;
    }
    private boolean aiBackupUiAlive(){return !isDestroyed()&&!isFinishing();}
    private Uri aiBackupCollection(){
        return android.provider.MediaStore.Downloads.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
    }
    private byte[] readAiBackup(Uri uri) throws IOException{
        try(InputStream in=getContentResolver().openInputStream(uri)){
            if(in==null)throw new IOException("Yedek açılamadı.");
            return bounded(in,AI_BACKUP_LIMIT);
        }
    }
    private void publishAiBackup(AiConnection snapshot,char[] password) throws Exception{
        byte[] encrypted=encryptAiBackup(snapshot,password);
        String stamp=new java.text.SimpleDateFormat("yyyyMMdd_HHmmss",Locale.ROOT).format(new Date());
        String filename=AI_BACKUP_PREFIX+stamp+"_"+UUID.randomUUID().toString().substring(0,8)+AI_BACKUP_SUFFIX;
        android.content.ContentValues values=new android.content.ContentValues();
        values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,filename);
        values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"application/octet-stream");
        values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,AI_BACKUP_PATH);
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
        Uri uri=getContentResolver().insert(aiBackupCollection(),values);
        if(uri==null)throw new IOException("Yedek oluşturulamadı.");
        boolean published=false;
        try{
            try(OutputStream out=getContentResolver().openOutputStream(uri,"w")){
                if(out==null)throw new IOException("Yedek yazılamadı.");
                out.write(encrypted);
            }
            byte[] check=readAiBackup(uri);
            if(!java.security.MessageDigest.isEqual(encrypted,check))throw new IOException("Yedek doğrulanamadı.");
            // Authenticate the actual saved file before making it visible.
            AiConnection restored=decryptAiBackup(check,password);
            if(!snapshot.base.equals(restored.base)||!snapshot.key.equals(restored.key))throw new IOException("Yedek eşleşmiyor.");
            android.content.ContentValues ready=new android.content.ContentValues();
            ready.put(android.provider.MediaStore.MediaColumns.IS_PENDING,0);
            if(getContentResolver().update(uri,ready,null,null)!=1)throw new IOException("Yedek tamamlanamadı.");
            published=true;
        }finally{
            // Only this operation's unfinished file is ever removed.
            if(!published)try{getContentResolver().delete(uri,null,null);}catch(Exception ignored){}
        }
    }
    private interface AiBackupPasswordAction{void run(char[] password);}
    private EditText aiBackupPasswordField(String hint){
        EditText field=new EditText(this);field.setSingleLine(true);field.setInputType(129);field.setHint(hint);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(128)});
        field.setSaveEnabled(false);
        if(android.os.Build.VERSION.SDK_INT>=26)field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        return field;
    }
    private static char[] aiBackupPasswordChars(EditText field){
        char[] chars=new char[field.length()];field.getText().getChars(0,chars.length,chars,0);return chars;
    }
    private void askAiBackupPassword(boolean create,AiBackupPasswordAction action){
        LinearLayout fields=new LinearLayout(this);fields.setOrientation(LinearLayout.VERTICAL);
        int pad=(int)(16*getResources().getDisplayMetrics().density);fields.setPadding(pad,0,pad,0);
        EditText password=aiBackupPasswordField("Yedek parolası (en az 12 karakter)");fields.addView(password);
        EditText repeat=create?aiBackupPasswordField("Parolayı tekrar girin"):null;
        if(repeat!=null)fields.addView(repeat);
        android.app.AlertDialog dlg=new android.app.AlertDialog.Builder(this).setTitle(create?"AI yedeğini şifrele":"AI yedek parolası")
            .setMessage(create?"Yalnızca kayıtlı AI adresi ve API anahtarı şifrelenir. Parolanızı saklayın; unutulursa yedek açılamaz.":"Yedek oluştururken kullandığınız parolayı girin.")
            .setView(fields).setNegativeButton("İptal",null).setPositiveButton(create?"Yedekle":"Doğrula",null).create();
        dlg.setOnDismissListener(d->{password.getText().clear();if(repeat!=null)repeat.getText().clear();});
        dlg.show();
        if(dlg.getWindow()!=null)dlg.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            char[] chars=aiBackupPasswordChars(password);
            if(chars.length<12){Arrays.fill(chars,'\0');password.setError("En az 12 karakter.");return;}
            if(repeat!=null){
                char[] again=aiBackupPasswordChars(repeat);
                boolean same=Arrays.equals(chars,again);Arrays.fill(again,'\0');
                if(!same){Arrays.fill(chars,'\0');repeat.setError("Parolalar eşleşmiyor.");return;}
            }
            dlg.dismiss();action.run(chars);
        });
    }
    private void showAiBackupMenu(){
        if(!aiBackupAvailable())return;
        new android.app.AlertDialog.Builder(this).setTitle("AI YEDEKLEME VE GERİ YÜKLEME")
            .setMessage("Yalnızca kaydedilmiş AI adresi, port ve API anahtarı.\n\nYedek konumu: İndirilenler / Dilekci_Scanner_AI_Yedekler\nDrive gerekmez. Kanal listeleri ve tarama kayıtları değişmez. Yeni kurulumda yedek dosyasını seçmeniz gerekebilir.")
            .setPositiveButton("AI yedekle",(d,w)->startAiBackup())
            .setNeutralButton("Geri yükle",(d,w)->showAiBackupFiles())
            .setNegativeButton("Kapat",null).show();
    }
    private void startAiBackup(){
        if(!aiBackupAvailable())return;
        AiConnection snapshot=aiConnection;
        if(!validAiBackupConnection(snapshot)){
            Toast.makeText(this,"Önce AI adresini ve API anahtarını kaydedin.",Toast.LENGTH_LONG).show();return;
        }
        askAiBackupPassword(true,password->{
            if(!aiBackupAvailable()||snapshot!=aiConnection){Arrays.fill(password,'\0');return;}
            aiBackupBusy=true;result.setText("AI ayarları şifreleniyor...");
            new Thread(()->{
                boolean ok=false;
                try{publishAiBackup(snapshot,password);ok=true;}catch(Exception ignored){}
                finally{Arrays.fill(password,'\0');}
                final boolean success=ok;
                runOnUiThread(()->{
                    aiBackupBusy=false;if(!aiBackupUiAlive())return;
                    String message=success?"AI yedeği doğrulandı ve cihazda kaydedildi.":"AI yedeği oluşturulamadı. Önceki yedekler korunur.";
                    result.setText(message);Toast.makeText(this,message,Toast.LENGTH_LONG).show();
                });
            },"ai-backup-write").start();
        });
    }
    private void showAiBackupFiles(){
        if(!aiBackupAvailable())return;
        aiBackupBusy=true;
        new Thread(()->{
            ArrayList<Uri> uris=new ArrayList<>();ArrayList<String> names=new ArrayList<>();
            try{
                Uri collection=aiBackupCollection();
                String id=android.provider.MediaStore.MediaColumns._ID,name=android.provider.MediaStore.MediaColumns.DISPLAY_NAME;
                String selection=android.provider.MediaStore.MediaColumns.RELATIVE_PATH+"=? AND "+
                    android.provider.MediaStore.MediaColumns.IS_PENDING+"=0 AND "+name+" LIKE ?";
                try(android.database.Cursor cursor=getContentResolver().query(collection,new String[]{id,name},
                        selection,new String[]{AI_BACKUP_PATH,AI_BACKUP_PREFIX+"%"+AI_BACKUP_SUFFIX},
                        android.provider.MediaStore.MediaColumns.DATE_ADDED+" DESC, "+id+" DESC")){
                    while(cursor!=null&&cursor.moveToNext()&&names.size()<30){
                        String filename=cursor.getString(1);
                        if(filename==null||!filename.startsWith(AI_BACKUP_PREFIX)||!filename.endsWith(AI_BACKUP_SUFFIX))continue;
                        uris.add(android.content.ContentUris.withAppendedId(collection,cursor.getLong(0)));
                        names.add(filename);
                    }
                }
            }catch(Exception ignored){}
            runOnUiThread(()->{
                aiBackupBusy=false;if(!aiBackupUiAlive())return;
                int count=names.size();names.add("Başka AI yedeği seç...");
                new android.app.AlertDialog.Builder(this).setTitle("AI yedeğini seç")
                    .setItems(names.toArray(new String[0]),(d,w)->{
                        if(w==count)pickAiBackupFile();else if(w>=0&&w<count)startAiRestore(uris.get(w));
                    }).setNegativeButton("İptal",null).show();
            });
        },"ai-backup-list").start();
    }
    private void pickAiBackupFile(){
        if(!aiBackupAvailable())return;
        for(String action:new String[]{Intent.ACTION_OPEN_DOCUMENT,Intent.ACTION_GET_CONTENT}){
            try{
                Intent intent=new Intent(action).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(intent,AI_BACKUP_PICK);return;
            }catch(android.content.ActivityNotFoundException ignored){}catch(SecurityException ignored){}
        }
        Toast.makeText(this,"Dosya seçici bulunamadı. Bu kurulumda oluşturulan cihaz yedekleri listeden açılabilir.",Toast.LENGTH_LONG).show();
    }
    private void startAiRestore(Uri uri){
        if(!aiBackupAvailable())return;
        askAiBackupPassword(false,password->{
            if(!aiBackupAvailable()){Arrays.fill(password,'\0');return;}
            aiBackupBusy=true;result.setText("AI yedeği doğrulanıyor...");
            new Thread(()->{
                AiConnection decoded=null;
                try{decoded=decryptAiBackup(readAiBackup(uri),password);}catch(Exception ignored){}
                finally{Arrays.fill(password,'\0');}
                final AiConnection restored=decoded;
                runOnUiThread(()->{
                    aiBackupBusy=false;if(!aiBackupUiAlive())return;
                    if(restored==null){
                        result.setText("AI yedeği açılamadı. Parola veya dosya geçersiz. Ayarlar korunur.");return;
                    }
                    new android.app.AlertDialog.Builder(this).setTitle("AI ayarlarını geri yükle?")
                        .setMessage("Yedek doğrulandı. Mevcut AI bağlantı ayarları yedekteki ayarlarla değiştirilecek. Kanal ve tarama kayıtları korunur.")
                        .setNegativeButton("İptal",(d,w)->result.setText("AI geri yükleme iptal edildi."))
                        .setPositiveButton("Geri yükle",(d,w)->{
                            if(!aiBackupAvailable())return;
                            if(saveAiSettings(restored)){
                                aiConnection=restored;
                                result.setText("AI ayarları güvenli şekilde geri yüklendi. Bağlantıyı AI AYARLARI bölümünde test edebilirsiniz.");
                                Toast.makeText(this,"AI geri yükleme başarılı.",Toast.LENGTH_LONG).show();
                            }else result.setText("AI ayarları geri yüklenemedi.");
                        }).show();
                });
            },"ai-backup-restore").start();
        });
    }

    // World TV AI restoration: expose existing Scanner review tools in one menu.
    // No new source discovery, automatic imports, permission changes or shared secrets.
    private void showAiCenter(EditText command,Button countrySearch,Button download){
        if(isFinishing()||isDestroyed())return;
        String[] items={
            "Katalog / kayıt inceleme",
            "PocketPal ayarları ve bağlantı testi",
            "AI ayarlarını yedekle / geri yükle",
            "Katalog envanteri",
            "Ortak yayıncı kaynak dizini (bilgi)",
            "M3U adayları • ülke / dünya geneli"
        };
        new android.app.AlertDialog.Builder(this).setTitle("AI MERKEZİ")
            .setItems(items,(d,w)->{
                switch(w){
                    case 0: showAiCenterReview(command,countrySearch,download);break;
                    case 1: showAiSettings();break;
                    case 2: showAiBackupMenu();break;
                    case 3: new android.app.AlertDialog.Builder(this)
                        .setTitle("Katalog envanteri").setMessage(extraCatalogInventory())
                        .setPositiveButton("Tamam",null).show();break;
                    case 4: showPublisherDirectory();break;
                    case 5: showReviewedM3uSearch(countrySearch,download);break;
                }
            }).setNegativeButton("Kapat",null).show();
    }

    // FINAL 191: exact reviewed source registry only. The command never produces URLs.
    // The existing quality service remains the only playback qualification step.
    private static final String AI_REVIEWED_M3U_PREFIX="AI M3U adayları • ";
    private static LinkedHashMap<String,String> reviewedM3uCandidates(CommonAiCommand plan)throws JSONException{
        LinkedHashMap<String,String> candidates=new LinkedHashMap<>();
        Map<String,String[]> registry=worldTvApprovedSources();
        ArrayList<String> urls=new ArrayList<>(registry.keySet());
        Collections.sort(urls);
        for(String url:urls){
            String[] meta=registry.get(url);
            if(meta==null||meta.length!=3)continue;
            if(plan.countries!=null&&!plan.countries.contains(meta[1]))continue;
            if(!plan.groups.contains(meta[2]))continue;
            java.net.URI uri=bulkHttps(url);
            if(uri==null||uri.getPath()==null||!uri.getPath().toLowerCase(Locale.ROOT).endsWith(".m3u8"))continue;
            if(BULK_BLOCKED.matcher(meta[0].toLowerCase(Locale.ROOT)).find()
                ||BULK_BLOCKED.matcher((uri.getHost()+"/"+uri.getPath()).toLowerCase(Locale.ROOT)).find())continue;
            candidates.put(url,M3U_META+new JSONObject().put("name",meta[0])
                .put("country",meta[1]).put("category",meta[2]).toString());
        }
        return candidates;
    }
    private void showReviewedM3uSearch(Button countrySearch,Button download){
        if(isFinishing()||isDestroyed()||!bulkReady())return;
        if(!countrySearch.isEnabled()||!download.isEnabled()){
            Toast.makeText(this,"Mevcut işlem tamamlanınca tekrar deneyin.",Toast.LENGTH_SHORT).show();return;
        }
        EditText input=new EditText(this);
        input.setSingleLine(true);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(500)});
        input.setHint("Örn. Tayland eğitim kanalları");
        input.setText("Tüm dünya");
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this)
            .setTitle("AI • M3U adayları")
            .setMessage("Ülke, ülkeler, kıta veya tüm dünya yazın. Yalnızca mevcut incelenmiş adres havuzu kullanılır; internetin tamamı taranmaz. Adaylar henüz oynatma testinden geçmiş değildir.")
            .setView(input).setNegativeButton("İptal",null).setPositiveButton("Adayları bul",null).create();
        dialog.show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String query=input.getText().toString().trim();
            try{
                CommonAiCommand plan=CommonAiCommand.parse(query,true);
                if(plan.minHeight!=null){input.setError("Çözünürlük ölçümü kalite testinde yapılır.");return;}
                LinkedHashMap<String,String> candidates=reviewedM3uCandidates(plan);
                TreeMap<String,Integer> countries=new TreeMap<>();
                for(String value:candidates.values()){
                    JSONObject meta=channelMetadata(value);
                    if(meta!=null){
                        String code=meta.optString("country");
                        countries.put(code,countries.getOrDefault(code,0)+1);
                    }
                }
                StringBuilder report=new StringBuilder("Kapsam: ").append(plan.scope)
                    .append("\nİncelenen adres havuzu: ").append(worldTvApprovedSources().size())
                    .append("\nBenzersiz M3U8 adayı: ").append(candidates.size())
                    .append("\nAday bulunan ülke: ").append(countries.size())
                    .append("\nOynatma testi: Henüz yapılmadı.\n");
                for(Map.Entry<String,Integer> item:countries.entrySet())
                    report.append("\n").append(CommonAiCommand.countryName(item.getKey())).append(": ").append(item.getValue());
                report.append("\n\nYalnızca mevcut adres havuzu işlendi. Tarama kendiliğinden başlamaz.");
                dialog.dismiss();
                android.app.AlertDialog.Builder summary=new android.app.AlertDialog.Builder(this)
                    .setTitle("M3U aday sonucu").setMessage(report.toString()).setNegativeButton("Kapat",null);
                if(!candidates.isEmpty())summary.setPositiveButton("Aday listesini hazırla",(d,w)->{
                    if(!bulkReady()||!countrySearch.isEnabled()||!download.isEnabled())return;
                    syncWorldTvFoldersIfNeeded();
                    if(!storageOK)return;
                    for(Map.Entry<String,LinkedHashMap<String,String>> old:saved.entrySet()){
                        if(old.getKey().startsWith(AI_REVIEWED_M3U_PREFIX)&&old.getValue().equals(candidates)){
                            selected.clear();selected.add(old.getKey());renderFolders();
                            result.append("\nAynı aday listesi zaten kayıtlı ve seçildi. Kalite testini siz başlatın.");
                            return;
                        }
                    }
                    int before=saved.size();
                    addFolder(AI_REVIEWED_M3U_PREFIX+plan.scope,candidates);
                    if(saved.size()>before)result.append("\nAday listesi seçildi. Kalite testini siz başlatın.");
                });
                summary.show();
            }catch(IllegalArgumentException e){input.setError(e.getMessage());}
            catch(Exception e){input.setError("Aday listesi okunamadı. Kayıtlar değişmedi.");}
        });
    }

    private void showAiCenterReview(EditText command,Button countrySearch,Button download){
        if(!countrySearch.isEnabled()||!download.isEnabled()){
            Toast.makeText(this,"Mevcut işlem tamamlanınca tekrar deneyin.",Toast.LENGTH_SHORT).show();
            return;
        }
        EditText input=new EditText(this);
        input.setSingleLine(true);
        input.setHint("Örn. Almanya eğitim kanallarını ara");
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(500)});
        input.setText(command.getText().toString());
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this)
            .setTitle("AI • Katalog / kayıt inceleme")
            .setMessage("Ülke, kıta veya kategori belirtin. Kanal adları ve mevcut kayıtlar incelenir; yeni yayın adresi üretilmez veya tarama başlatılmaz.")
            .setView(input).setNegativeButton("İptal",null).setPositiveButton("İncele",null).create();
        dialog.show();
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String query=input.getText().toString().trim();
            if(query.isEmpty()){input.setError("Bir komut yazın.");return;}
            if(!countrySearch.isEnabled()||!download.isEnabled()){
                dialog.dismiss();
                Toast.makeText(this,"Mevcut işlem tamamlanınca tekrar deneyin.",Toast.LENGTH_SHORT).show();
                return;
            }
            dialog.dismiss();
            dispatchCommonAi(query,countrySearch,download);
        });
    }

    private void showAiSettings(){
        if(aiConnectionTestBusy||aiBackupBusy){Toast.makeText(this,"AI işlemi devam ediyor.",Toast.LENGTH_SHORT).show();return;}
        final AiConnection before=aiConnection;
        LinearLayout fields=new LinearLayout(this);fields.setOrientation(LinearLayout.VERTICAL);
        EditText server=new EditText(this);server.setSingleLine(true);server.setHint("http://192.168.x.x:8080");server.setText(before.base);fields.addView(server);
        EditText key=new EditText(this);key.setSingleLine(true);key.setInputType(129);
        key.setHint(before.key.isEmpty()?"PocketPal API anahtarı":"Anahtar kayıtlı • değiştirmek için gir");key.setSaveEnabled(false);
        if(android.os.Build.VERSION.SDK_INT>=26)key.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO);
        fields.addView(key);
        Button reset=new Button(this);reset.setText("IP VE ANAHTARI SİL");fields.addView(reset);
        Button aiBackup=new Button(this);aiBackup.setText("AI YEDEKLE / GERİ YÜKLE");fields.addView(aiBackup);
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("AI AYARLARI")
            .setMessage("IP ve port düzenlenebilir. Aynı adres için anahtarı boş bırakırsanız mevcut anahtar korunur. Yeni adreste anahtarı bir kez yeniden girin. HTTP yalnızca kendi güvenilir yerel ağınızda kullanılmalıdır; şifreli değildir.")
            .setView(fields).setNegativeButton("İptal",null)
            .setNeutralButton("AI kapat",(d,w)->confirmClearAiConnection(true))
            .setPositiveButton("Kaydet ve test et",null).create();
        dialog.setOnDismissListener(d->key.getText().clear());
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        reset.setOnClickListener(v->{dialog.dismiss();confirmClearAiConnection(false);});
        aiBackup.setOnClickListener(v->{dialog.dismiss();showAiBackupMenu();});
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String base=normalizeAiBase(server.getText().toString());
            String entered=key.getText().toString().trim();
            if(base==null){server.setError("Yerel IPv4 adresi ve port girin.");return;}
            String secret=entered.isEmpty()&&base.equals(before.base)?before.key:entered;
            if(!validAiKey(secret)){key.setError("Geçerli API anahtarını girin (yeni adres için gerekli).");return;}
            AiConnection saved=new AiConnection(base,secret);
            if(!saveAiSettings(saved)){result.setText("AI ayarları güvenli şekilde kaydedilemedi.");return;}
            aiConnection=saved;
            dialog.dismiss();aiConnectionTestBusy=true;
            result.setText("AI ayarları kalıcı kaydedildi. Bağlantı test ediliyor...");
            new Thread(()->{
                String report;
                try {
                    JSONArray models=aiRequest("/v1/models",null,saved).getJSONArray("data");
                    if(models.length()==0)throw new IOException("Sunucu erişilebilir fakat model yüklü değil.");
                    try {
                        String code=askCountry("Meksika",saved);
                        report="MX".equals(code)?"AI bağlantısı başarılı. Model testi: MX.":"Sunucu ve model listesi başarılı; ülke cevabı yanlış.";
                    }catch(Exception e){report="Model listesi başarılı; cevap testi: "+aiError(e);}
                }catch(Exception e){report="AI sunucu testi: "+aiError(e);}
                final String message=report;
                runOnUiThread(()->{aiConnectionTestBusy=false;if(!isDestroyed()&&!isFinishing())result.setText(message);});
            }).start();
        });
    }
    private JSONObject aiRequest(String path,JSONObject payload,AiConnection connection) throws Exception {
        return aiRequest(path,payload,connection,20000);
    }
    private JSONObject aiRequest(String path,JSONObject payload,AiConnection connection,int readTimeoutMs) throws Exception {
        if(connection!=aiConnection||!connection.base.equals(normalizeAiBase(connection.base))||!validAiKey(connection.key))
            throw new IOException("AI kapalı veya bağlantı ayarı değişti.");
        if(!path.equals("/v1/models")&&!path.equals("/v1/chat/completions"))throw new IOException("AI API yolu geçersiz.");
        // Keep the original proven transport for the existing endpoint, and normal TLS for HTTPS.
        if(connection.base.equals(AI_DEFAULT_BASE)||connection.base.startsWith("https://")){
            java.net.HttpURLConnection c=(java.net.HttpURLConnection)new URL(connection.base+path).openConnection(java.net.Proxy.NO_PROXY);
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(3500);c.setReadTimeout(readTimeoutMs);c.setUseCaches(false);
            c.setRequestProperty("Authorization","Bearer "+connection.key);
            try{
                if(payload!=null){c.setRequestMethod("POST");c.setDoOutput(true);c.setRequestProperty("Content-Type","application/json");try(OutputStream out=c.getOutputStream()){out.write(payload.toString().getBytes(StandardCharsets.UTF_8));}}
                int http=c.getResponseCode();
                if(http!=200)throw new IOException("HTTP "+http);
                try(InputStream in=c.getInputStream()){return new JSONObject(new String(bounded(in,256*1024),StandardCharsets.UTF_8));}
            }finally{c.disconnect();}
        }
        // This reserved hostname is explicitly permitted only in the app network configuration.
        // Its per-request DNS resolver maps exclusively to the user-selected private IPv4.
        // No system DNS, public hosts, proxy, redirect or global cleartext opt-in is used.
        URL endpoint=new URL(connection.base);
        final java.net.InetAddress local=java.net.InetAddress.getByAddress(aiLocalIp(endpoint.getHost()));
        okhttp3.OkHttpClient client=new okhttp3.OkHttpClient.Builder()
            .dns(host->{if(!AI_LOCAL_HTTP_HOST.equals(host))throw new java.net.UnknownHostException("Yerel AI adresi değil.");return Collections.singletonList(local);})
            .proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .connectTimeout(3500,java.util.concurrent.TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs,java.util.concurrent.TimeUnit.MILLISECONDS)
            .writeTimeout(20000,java.util.concurrent.TimeUnit.MILLISECONDS)
            .connectionPool(new okhttp3.ConnectionPool(0,1,java.util.concurrent.TimeUnit.SECONDS)).build();
        okhttp3.Request.Builder request=new okhttp3.Request.Builder()
            .url("http://"+AI_LOCAL_HTTP_HOST+":"+endpoint.getPort()+path)
            .header("Host",endpoint.getHost()+":"+endpoint.getPort())
            .header("Authorization","Bearer "+connection.key);
        if(payload!=null)request.post(okhttp3.RequestBody.create(okhttp3.MediaType.parse("application/json"),payload.toString()));
        try(okhttp3.Response response=client.newCall(request.build()).execute()){
            if(response.code()!=200)throw new IOException("HTTP "+response.code());
            okhttp3.ResponseBody body=response.body();
            if(body==null)throw new IOException("Boş AI yanıtı");
            try(InputStream in=body.byteStream()){return new JSONObject(new String(bounded(in,256*1024),StandardCharsets.UTF_8));}
        }finally{client.connectionPool().evictAll();}
    }
    private String aiError(Exception e){
        if(e instanceof java.net.SocketTimeoutException)return "Zaman aşımı.";
        if(e instanceof java.net.ConnectException)return "Sunucuya bağlantı kurulamadı.";
        if(e instanceof java.net.NoRouteToHostException)return "Yerel ağ erişilemiyor.";
        if(e instanceof org.json.JSONException)return "API yanıt biçimi beklenenden farklı.";
        String m=e.getMessage();
        if(m!=null){
            if(m.equals("HTTP 401")||m.equals("HTTP 403"))return m+" - API anahtarı veya erişim izni reddedildi.";
            if(m.matches("HTTP [0-9]{3}"))return m;
            if(m.toLowerCase(Locale.ROOT).contains("cleartext"))return "Android HTTP ağ izni engelliyor.";
            if(m.equals("Sunucu erişilebilir fakat model yüklü değil.")||m.equals("Model geçerli ülke kodu döndürmedi."))return m;
        }
        return "Bağlantı veya API hatası: "+e.getClass().getSimpleName();
    }
    private String askCountry(String query) throws Exception {
        return askCountry(query,aiConnection);
    }
    private String askCountry(String query,AiConnection connection) throws Exception {
        if(connection.key.isEmpty())throw new IOException("AI disabled");
        JSONArray models=aiRequest("/v1/models",null,connection).getJSONArray("data");
        String model=models.getJSONObject(0).getString("id");
        JSONArray messages=new JSONArray();
        messages.put(new JSONObject().put("role","system").put("content","Identify the country in the user text. Return only its ISO 3166-1 alpha-2 code, or UNKNOWN. Example: Meksika -> MX."));
        messages.put(new JSONObject().put("role","user").put("content",query));
        JSONObject payload=new JSONObject().put("model",model).put("messages",messages).put("temperature",0).put("max_tokens",12).put("stream",false);
        String code=aiRequest("/v1/chat/completions",payload,connection).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim().toUpperCase(Locale.ROOT);
        if(!Arrays.asList(Locale.getISOCountries()).contains(code))throw new IOException("Model geçerli ülke kodu döndürmedi.");
        return code;
    }
    // FINAL 185: common World TV / Scanner read-only command review.
    // No network, export, playback, new source, or database write in this path.
    private static final class CommonAiCommand {
        private static final Locale TR=new Locale("tr","TR");
        private static final String B="(?<![a-z0-9])", E="(?![a-z0-9])";
        private static final Set<String> CODES=new HashSet<>(Arrays.asList(Locale.getISOCountries()));
        private static final Set<String> SAFE=words("haber belgesel eğitim yerel ulusal");
        private static final Set<String> DIRECTORY=words("haber belgesel eğitim yerel ulusal film dizi çocuk spor müzik genel eğlence kültür bilim");
        private static final Set<String> NEUTRAL=words("simdi bana lutfen bul ara goster listele getir ve ile tv televizyon kanal kanallar kanallari kanallarini yayin yayinlari yayinlarini kategori kategoriler kategorileri tum butun hepsi all kayitli izinli onayli mevcut kayitlari kayitlar kayit nin nun in un daki deki ulkeye ulkelere gore olarak en az uzeri olanlari olan minimum cozunurluk kalite kalitesinde olculen dogrulanmis");
        private static final Map<String,String[]> STEMS=new LinkedHashMap<>();
        private static final Map<String,String[]> REGIONS=new LinkedHashMap<>();
        private static final List<Alias> ALIASES=new ArrayList<>();
        private static final String[] SUFFIX={"","lar","ler","lari","leri","larini","lerini","i","u"};
        private static final java.util.regex.Pattern GLOBAL=pattern("tum dunya|butun dunya|dunya geneli[a-z]*|dunya capinda|dunya ulkeleri[a-z]*|tum ulkeler[a-z]*|butun ulkeler[a-z]*|worldwide|all countries|global");
        private static final java.util.regex.Pattern ALL=pattern("(?:tum|butun|all)\\s+(?:kategoriler[a-z]*|categories)");
        private static final java.util.regex.Pattern MARKED=pattern("kayitli[a-z]*|izinli[a-z]*|onayli[a-z]*|mevcut|olculen|dogrulanmis|kalite[a-z]*");
        private static final java.util.regex.Pattern BLOCK=pattern("18\\+|xxx|adult|porn[a-z]*|erotik|yetiskin[a-z]*");
        private static final java.util.regex.Pattern EXCLUDE=pattern("haric|disinda|olmasin|istemiyorum|istemedigim|degil|without|except|exclude|not");
        private static final java.util.regex.Pattern EDUCATION=pattern("egitim(?:i|ler|leri)?");
        private static final java.util.regex.Pattern[] QUALITY={pattern("4k|uhd|2160p"),pattern("full[ -]?hd|fhd|1080p"),pattern("hd|720p")};
        private static final int[] HEIGHTS={2160,1080,720};
        static {
            STEMS.put("yerel",new String[]{"yerel","local","regional","bolgesel"});
            STEMS.put("ulusal",new String[]{"ulusal","national"});
            STEMS.put("belgesel",new String[]{"belgesel","documentary","documentaries"});
            STEMS.put("film",new String[]{"film","sinema","movie","movies","films"});
            STEMS.put("dizi",new String[]{"dizi","series"});
            STEMS.put("çocuk",new String[]{"cocuk","kids","children"});
            STEMS.put("spor",new String[]{"spor","sport","sports"});
            STEMS.put("haber",new String[]{"haber","news"});
            STEMS.put("müzik",new String[]{"muzik","music"});
            STEMS.put("genel",new String[]{"genel","general"});
            STEMS.put("eğlence",new String[]{"eglence","entertainment"});
            STEMS.put("kültür",new String[]{"kultur","culture"});
            STEMS.put("bilim",new String[]{"bilim","science"});
            // Directory geography; transcontinental countries can be included in both scopes.
            REGIONS.put("kuzey amerika",new String[]{"Kuzey Amerika","US","CA","MX","AG","AI","AW","BB","BL","BM","BQ","BS","BZ","CR","CU","CW","DM","DO","GD","GL","GP","GT","HN","HT","JM","KN","KY","LC","MF","MQ","MS","NI","PA","PM","PR","SV","SX","TC","TT","VC","VG","VI"});
            REGIONS.put("guney amerika",new String[]{"Güney Amerika","AR","BO","BR","CL","CO","EC","FK","GF","GY","PE","PY","SR","UY","VE"});
            REGIONS.put("avrupa",("Avrupa AD AL AM AT AX AZ BA BE BG BY CH CY CZ DE DK EE ES FI FO FR GB GE GG GI GR HR HU IE IM IS IT JE KZ LI LT LU LV MC MD ME MK MT NL NO PL PT RO RS RU SE SI SJ SK SM TR UA VA").split(" "));
            REGIONS.put("asya",("Asya AE AF AM AZ BD BH BN BT CN CY GE HK ID IL IN IQ IR JO JP KG KH KP KR KW KZ LA LB LK MM MN MO MV MY NP OM PH PK PS QA RU SA SG SY TH TJ TL TM TR TW UZ VN YE").split(" "));
            REGIONS.put("afrika",("Afrika AO BF BI BJ BW CD CF CG CI CM CV DJ DZ EG EH ER ET GA GH GM GN GQ GW KE KM LR LS LY MA MG ML MR MU MW MZ NA NE NG RE RW SC SD SH SL SN SO SS ST SZ TD TG TN TZ UG YT ZA ZM ZW").split(" "));
            REGIONS.put("okyanusya",("Okyanusya AS AU CK FJ FM GU KI MH MP NC NF NR NU NZ PF PG PN PW SB TK TO TV UM VU WF WS").split(" "));
            REGIONS.put("antarktika",("Antarktika AQ BV GS HM TF").split(" "));
            for(String code:Locale.getISOCountries()){
                Locale locale=new Locale("",code);
                for(String name:new String[]{countryName(code),locale.getDisplayCountry(TR),locale.getDisplayCountry(Locale.ENGLISH)}) {
                    String a=norm(name).trim();if(a.length()>=3)addAlias(a,code);
                }
            }
            String[][] extra={{"deutschland","DE"},{"amerika","US"},{"united states of america","US"},{"usa","US"},{"abd","US"},{"birlesik krallik","GB"},{"uk","GB"},{"ingiltere","GB"},{"turkey","TR"},{"turkiye","TR"},{"czech republic","CZ"}};
            for(String[] a:extra)addAlias(a[0],a[1]);
            Collections.sort(ALIASES,(a,b)->Integer.compare(b.name.length(),a.name.length()));
        }
        private static Set<String> words(String s){return new LinkedHashSet<>(Arrays.asList(s.split(" ")));}
        private static String norm(String s){return Normalizer.normalize(s.toLowerCase(Locale.ROOT).replace('ı','i'),Normalizer.Form.NFD).replaceAll("\\p{M}+","");}
        private static java.util.regex.Pattern pattern(String body){return java.util.regex.Pattern.compile(B+"(?:"+body+")"+E);}
        private static java.util.regex.Pattern regionPattern(String a){return pattern(java.util.regex.Pattern.quote(a)+"(?:daki|deki|nin|nun|in|un)?");}
        private static boolean has(java.util.regex.Pattern p,String s){return p.matcher(s).find();}
        private static String remove(java.util.regex.Pattern p,String s){return p.matcher(s).replaceAll(" ");}
        private static String countryName(String c){
            switch(c){case "US":return "ABD";case "GB":return "İngiltere";case "KR":return "Güney Kore";default:return new Locale("",c).getDisplayCountry(TR);}
        }
        private static final class Alias {
            final String name,code; final java.util.regex.Pattern p;
            Alias(String a,String c){name=a;code=c;p=pattern(java.util.regex.Pattern.quote(a)+"(?:nin|nun|in|un)?");}
        }
        private static void addAlias(String a,String c){for(Alias x:ALIASES)if(x.name.equals(a)&&x.code.equals(c))return;ALIASES.add(new Alias(a,c));}
        private static final class Hit {
            final int start,end;final String code;
            Hit(int s,int e,String c){start=s;end=e;code=c;}
        }
        private static Set<String> countries(String command){
            Set<String> out=new LinkedHashSet<>();
            java.util.regex.Matcher m=java.util.regex.Pattern.compile("\\(([A-Za-z]{2})\\)").matcher(command);
            while(m.find()){String cc=m.group(1).toUpperCase(Locale.ROOT);if(CODES.contains(cc))out.add(cc);}
            m=java.util.regex.Pattern.compile("^([A-Z]{2})(?=\\s|:|$)").matcher(command.trim());
            if(m.find()&&CODES.contains(m.group(1))&&!"VE".equals(m.group(1)))out.add(m.group(1));
            String s=norm(command);List<Hit> hits=new ArrayList<>(),accepted=new ArrayList<>();
            for(Alias a:ALIASES){m=a.p.matcher(s);while(m.find())hits.add(new Hit(m.start(),m.end(),a.code));}
            Collections.sort(hits,(a,b)->Integer.compare(b.end-b.start,a.end-a.start));
            for(Hit x:hits){
                boolean covered=false;
                for(Hit y:accepted)if(y.start<=x.start&&y.end>=x.end&&(y.start!=x.start||y.end!=x.end)){covered=true;break;}
                if(!covered){accepted.add(x);out.add(x.code);}
            }
            return out;
        }
        private static List<String> regions(String s){List<String> out=new ArrayList<>();for(String r:REGIONS.keySet())if(has(regionPattern(r),s))out.add(r);return out;}
        private static Set<String> categories(String s){
            Set<String> tokens=new HashSet<>(Arrays.asList(s.split("[^a-z0-9]+")));
            Set<String> result=new LinkedHashSet<>();
            for(Map.Entry<String,String[]> entry:STEMS.entrySet())
                for(String a:entry.getValue())for(String suffix:SUFFIX)if(tokens.contains(a+suffix))result.add(entry.getKey());
            if(has(EDUCATION,s))result.add("eğitim");
            return result;
        }
        private static Set<Integer> quality(String command){
            String s=norm(command);Set<Integer> out=new LinkedHashSet<>();
            for(int i=0;i<QUALITY.length;i++)if(has(QUALITY[i],s)){out.add(HEIGHTS[i]);s=remove(QUALITY[i],s);}
            return out;
        }
        private static boolean blocked(String command){String s=norm(command);return has(BLOCK,s)||has(EXCLUDE,s);}
        private static boolean needsReview(String command){
            String s=norm(command);
            return blocked(command)||has(MARKED,s)||countries(command).size()>1||!regions(s).isEmpty()||!quality(command).isEmpty()||!categories(s).isEmpty()||has(ALL,s);
        }
        private static boolean isStoredReview(String command){
            String n=norm(command);
            return has(MARKED,n)||!quality(command).isEmpty();
        }
        final Set<String> countries,groups;final String scope;final Integer minHeight;
        CommonAiCommand(Set<String> c,Set<String> g,String s,Integer h){countries=c;groups=g;scope=s;minHeight=h;}
        static CommonAiCommand parse(String command){return parse(command,false);}
        static CommonAiCommand parse(String command,boolean directory){
            if(blocked(command))throw new IllegalArgumentException("Bu komut desteklenen kayıt incelemesi kapsamında değil.");
            String rest=norm(command);List<String> regions=regions(rest);
            for(String region:regions)rest=remove(regionPattern(region),rest);
            Set<String> cc=countries(regions.isEmpty()?command:rest);
            boolean bareWorld=norm(command).trim().equals("dunya");
            boolean global=bareWorld||has(GLOBAL,norm(command));
            if((global&&(!regions.isEmpty()||!cc.isEmpty()))||(!regions.isEmpty()&&!cc.isEmpty()))
                throw new IllegalArgumentException("Dünya geneli, kıta veya ülke listesinden yalnızca bir kapsam seçin.");
            if(!global&&regions.isEmpty()&&cc.isEmpty())throw new IllegalArgumentException("Ülke, kıta veya tüm dünya belirtin.");
            Set<String> selected=new LinkedHashSet<>();List<String> labels=new ArrayList<>();
            if(global){selected=null;labels.add("Dünya geneli");}
            else if(!regions.isEmpty())for(String r:regions){String[] a=REGIONS.get(r);labels.add(a[0]);for(int i=1;i<a.length;i++)selected.add(a[i]);}
            else {selected.addAll(cc);for(String c:new TreeSet<>(cc))labels.add(countryName(c));}
            rest=bareWorld?"":remove(GLOBAL,rest);
            for(Alias a:ALIASES)if(cc.contains(a.code))rest=remove(a.p,rest);
            for(String c:cc)rest=remove(pattern(c.toLowerCase(Locale.ROOT)),rest);
            boolean all=has(ALL,rest);rest=remove(ALL,rest);
            Set<String> requested=categories(remove(pattern("tum|butun|hepsi|all"),rest));
            Set<String> supported=directory?DIRECTORY:SAFE;
            if(!supported.containsAll(requested))throw new IllegalArgumentException("Bu kategori seçilen kayıt inceleme kipinde desteklenmiyor.");
            Set<String> groups=all||requested.isEmpty()?new LinkedHashSet<>(supported):requested;
            Set<Integer> quality=quality(command);
            if(quality.size()>1)throw new IllegalArgumentException("Bir minimum görüntü kalitesi belirtin.");
            for(int i:new int[]{1,0,2})rest=remove(QUALITY[i],rest);
            rest=remove(pattern("(?:tekrarlanan|mukerrer)\\s+kayitlari\\s+(?:gosterme|ayikla)"),rest);
            for(String w:rest.split("[^a-z0-9]+"))if(!w.isEmpty()&&!NEUTRAL.contains(w)&&categories(w).isEmpty())
                throw new IllegalArgumentException("Komutta desteklenmeyen ek filtre var. Ülke/kıta, kategori ve isteğe bağlı minimum çözünürlük belirtin.");
            return new CommonAiCommand(selected,groups,join(labels),quality.isEmpty()?null:quality.iterator().next());
        }
        private static String join(Collection<String> xs){StringBuilder b=new StringBuilder();for(String s:xs){if(b.length()>0)b.append(", ");b.append(s);}return b.toString();}
        // Match only exact reviewed identities already present in the snapshot.
        String report(Map<String,String[]> approved,Collection<? extends Map<String,String>> folders){
            List<String[]> matches=new ArrayList<>();
            Set<String> seen=new HashSet<>();
            for(Map.Entry<String,String[]> entry:approved.entrySet()){
                String[] meta=entry.getValue();
                if((countries!=null&&!countries.contains(meta[1]))||!groups.contains(meta[2]))continue;
                for(Map<String,String> folder:folders)if(folder.containsKey(entry.getKey())){if(seen.add(entry.getKey()))matches.add(meta);break;}
            }
            Collections.sort(matches,(a,b)->{int c=a[1].compareTo(b[1]);return c!=0?c:a[0].compareTo(b[0]);});
            StringBuilder out=new StringBuilder("Yöntem: Scanner tarzı hızlı yerel komut • PocketPal kullanılmadı.\n");
            out.append("Kapsam: ").append(scope).append("\nKategori: ").append(join(new TreeSet<>(groups))).append("\nÖnceden incelenmiş adaylarla eşleşen benzersiz kayıt: ").append(matches.size()).append("\n");
            if(minHeight!=null){
                out.append("İstenen en düşük çözünürlük: ").append(minHeight).append("p\nKalitesi doğrulanmış: 0\nKalitesi bilinmeyen: ").append(matches.size()).append("\n");
                out.append("Bu kayıt incelemesinde ölçülen çözünürlük doğrulanmadığı için adaylar kalite koşulunu geçmiş sayılmaz.\n");
            }else{
                Map<String,List<String>> byCountry=new TreeMap<>();
                for(String[] row:matches){if(!byCountry.containsKey(row[1]))byCountry.put(row[1],new ArrayList<>());byCountry.get(row[1]).add(row[0]);}
                if(!byCountry.isEmpty())out.append("\n");
                for(Map.Entry<String,List<String>> entry:byCountry.entrySet()){
                    out.append(countryName(entry.getKey())).append(": ").append(entry.getValue().size()).append("\n");
                    for(String name:entry.getValue())out.append("• ").append(name).append("\n");
                }
            }
            return out.append("\nYalnızca mevcut kayıtlarla eşleşen, daha önce incelenmiş adayların özeti. Yayın izni, içerik uygunluğu veya oynatma doğrulanmadı. Yeni kaynak etkinleştirilmedi. Kanal ve arşiv kayıtları değişmedi.").toString();
        }
    }

    // FINAL 186: channel directory metadata only. Never read stream catalogs,
    // publisher playback pages, or playlist addresses and never add playable channels.
    private static final class AiDirectoryEntry {
        final String name,country; final Set<String> groups;
        AiDirectoryEntry(String n,String c,Set<String> g){name=n;country=c;groups=g;}
    }
    private static final class AiDirectoryResult {
        final List<AiDirectoryEntry> items;
        final Map<String,Integer> categoryCounts=new TreeMap<>();
        final Set<String> countries=new HashSet<>();
        final int sourceSize,excluded,duplicates;
        AiDirectoryResult(List<AiDirectoryEntry> i,int s,int e,int d){
            items=i;sourceSize=s;excluded=e;duplicates=d;
            for(AiDirectoryEntry row:i){countries.add(row.country);for(String g:row.groups)categoryCounts.put(g,categoryCounts.containsKey(g)?categoryCounts.get(g)+1:1);}
        }
    }
    private static final java.util.regex.Pattern DIRECTORY_BLOCKED=java.util.regex.Pattern.compile(
        "(?<![a-z0-9])(?:adult[a-z]*|xxx|porn[a-z]*|nsfw|18plus|18\\+|erotik[a-z]*|yetiskin[a-z]*|casino[a-z]*|gambling[a-z]*|betting[a-z]*|bahis[a-z]*|tobacco|vape|alcohol)(?![a-z0-9])");
    private static String aiDirectoryCategory(String text){
        String s=CommonAiCommand.norm(text.trim());
        switch(s){
            case "local":case "regional":case "yerel":return "yerel";
            case "national":case "ulusal":return "ulusal";
            case "news":case "haber":return "haber";
            case "documentary":case "documentaries":case "belgesel":return "belgesel";
            case "education":case "educational":case "egitim":return "eğitim";
            case "movies":case "movie":case "film":case "sinema":return "film";
            case "series":case "dizi":return "dizi";
            case "kids":case "children":case "cocuk":return "çocuk";
            case "sports":case "sport":case "spor":return "spor";
            case "music":case "muzik":return "müzik";
            case "general":case "genel":return "genel";
            case "entertainment":case "eglence":return "eğlence";
            case "culture":case "kultur":return "kültür";
            case "science":case "bilim":return "bilim";
            default:return null;
        }
    }
    private static AiDirectoryEntry aiDirectoryRow(JSONObject row,CommonAiCommand plan){
        if(row==null||!Boolean.FALSE.equals(row.opt("is_nsfw"))||!row.isNull("closed"))return null;
        if(!(row.opt("name") instanceof String)||!(row.opt("country") instanceof String))return null;
        String name=row.optString("name").trim(),cc=row.optString("country").trim().toUpperCase(Locale.ROOT);
        if(!CommonAiCommand.CODES.contains(cc)||name.isEmpty()||name.length()>160||
            name.matches("(?s).*\\p{Cntrl}.*")||name.contains("://")||name.contains("@")||
            DIRECTORY_BLOCKED.matcher(CommonAiCommand.norm(name)).find())return null;
        JSONArray tags=row.optJSONArray("categories");
        if(tags==null||tags.length()==0||tags.length()>30)return null;
        Set<String> groups=new TreeSet<>();
        // All categories must be recognizable directory categories; unknown or
        // disallowed categories never yield an individual displayed record.
        for(int j=0;j<tags.length();j++){
            Object tag=tags.opt(j);if(!(tag instanceof String))return null;
            String category=aiDirectoryCategory((String)tag);if(category==null)return null;
            groups.add(category);
        }
        if(plan.countries!=null&&!plan.countries.contains(cc))return null;
        if(Collections.disjoint(groups,plan.groups))return null;
        return new AiDirectoryEntry(name,cc,groups);
    }
    private static AiDirectoryResult aiDirectorySelect(JSONArray rows,CommonAiCommand plan){
        Map<String,AiDirectoryEntry> unique=new LinkedHashMap<>();int skipped=0,duplicates=0;
        for(int i=0;i<rows.length();i++){
            AiDirectoryEntry row=aiDirectoryRow(rows.optJSONObject(i),plan);
            if(row==null){skipped++;continue;}
            String key=row.country+"|"+CommonAiCommand.norm(row.name).replaceAll("\\s+"," ").trim();
            AiDirectoryEntry prior=unique.get(key);
            if(prior==null)unique.put(key,row);
            else {duplicates++;prior.groups.addAll(row.groups);}
        }
        List<AiDirectoryEntry> entries=new ArrayList<>(unique.values());
        Collections.sort(entries,(a,b)->{int c=a.country.compareTo(b.country);return c==0?a.name.compareToIgnoreCase(b.name):c;});
        return new AiDirectoryResult(entries,rows.length(),skipped,duplicates);
    }
    private JSONArray aiDirectoryCache;
    private long aiDirectoryCacheAt;
    private JSONArray aiDirectoryMetadata()throws Exception{
        long now=android.os.SystemClock.elapsedRealtime();
        if(aiDirectoryCache!=null&&now-aiDirectoryCacheAt<300000)return aiDirectoryCache;
        JSONArray rows=catalog("channels"); // Existing channel metadata endpoint, NOT streams.
        aiDirectoryCache=rows;aiDirectoryCacheAt=android.os.SystemClock.elapsedRealtime();return rows;
    }
    private void showAiDirectory(CommonAiCommand plan,AiDirectoryResult data,double seconds){
        if(isFinishing()||isDestroyed())return;
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);body.setPadding(dp(16),dp(8),dp(16),dp(8));
        TextView summary=new TextView(this);
        StringBuilder text=new StringBuilder("Kapsam: ").append(plan.scope).append("\nBenzersiz kanal adı: ").append(data.items.size())
            .append(" | Ülke: ").append(data.countries.size()).append("\nKatalog: ").append(data.sourceSize)
            .append(" | Tekrar: ").append(data.duplicates).append(" | Eşleşmeyen/elenen: ").append(data.excluded)
            .append("\nSüre: ").append(String.format(Locale.ROOT,"%.2f",seconds)).append(" sn")
            .append("\nKaynak: mevcut kanal meta veri kataloğu. Yayın izni, yaş uygunluğu ve oynatma doğrulanmış değildir. Yayın adresleri yoktur; kanal kayıtları değişmez.");
        summary.setText(text.toString());body.addView(summary);
        TextView pageLabel=new TextView(this);body.addView(pageLabel);
        ListView rows=new ListView(this);body.addView(rows,new LinearLayout.LayoutParams(-1,dp(250)));
        LinearLayout nav=new LinearLayout(this);nav.setOrientation(LinearLayout.HORIZONTAL);
        Button previous=new Button(this),next=new Button(this);previous.setText("ÖNCEKİ");next.setText("SONRAKİ");
        nav.addView(previous,new LinearLayout.LayoutParams(0,-2,1));nav.addView(next,new LinearLayout.LayoutParams(0,-2,1));body.addView(nav);
        final int pageSize=100;final int[] page={0};
        final int pages=Math.max(1,(data.items.size()+pageSize-1)/pageSize);
        Runnable render=()->{
            int from=page[0]*pageSize,to=Math.min(from+pageSize,data.items.size());
            List<String> labels=new ArrayList<>();
            for(int i=from;i<to;i++){
                AiDirectoryEntry row=data.items.get(i);
                labels.add((i+1)+". "+CommonAiCommand.countryName(row.country)+" • "+row.name+"\n"+CommonAiCommand.join(row.groups));
            }
            if(labels.isEmpty())labels.add("Uygun eşleşme bulunamadı.");
            rows.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_list_item_1,labels));
            pageLabel.setText("Sayfa "+(page[0]+1)+"/"+pages+" • "+(data.items.isEmpty()?0:from+1)+"–"+to+" / "+data.items.size());
            previous.setEnabled(page[0]>0);next.setEnabled(page[0]+1<pages);
            rows.setSelection(0);
        };
        previous.setOnClickListener(v->{if(page[0]>0){page[0]--;render.run();}});
        next.setOnClickListener(v->{if(page[0]+1<pages){page[0]++;render.run();}});
        render.run();
        new android.app.AlertDialog.Builder(this).setTitle("AI • Kanal adları kataloğu").setView(body)
            .setNeutralButton("Kategori özeti",(d,w)->{
                StringBuilder report=new StringBuilder("Benzersiz kanal adı: ").append(data.items.size()).append("\nBir kanal birden fazla kategori içerebilir.\n");
                for(Map.Entry<String,Integer> cat:data.categoryCounts.entrySet())report.append("\n").append(cat.getKey()).append(": ").append(cat.getValue());
                new android.app.AlertDialog.Builder(this).setTitle("Kategori özeti").setMessage(report.toString())
                    .setPositiveButton("Listeye dön",(d2,w2)->showAiDirectory(plan,data,seconds)).show();
            }).setPositiveButton("Tamam",null).show();
    }

    private void dispatchCommonAi(String command,Button countrySearch,Button download){
        if(command.isEmpty()||command.length()>500){result.setText("Geçerli bir ülke veya AI komutu yazın.");return;}
        final LinkedHashMap<String,LinkedHashMap<String,String>> snapshot=new LinkedHashMap<>(saved);
        final boolean readable=storageOK;
        countrySearch.setEnabled(false);download.setEnabled(false);
        new Thread(()->{
            long started=android.os.SystemClock.elapsedRealtime();
            boolean local=CommonAiCommand.isStoredReview(command);
            CommonAiCommand parsed=null;AiDirectoryResult directory=null;
            String message=null,title="Hızlı AI • Kayıt incelemesi";
            try{
                parsed=CommonAiCommand.parse(command,!local);
                if(local){
                    if(!readable)throw new IllegalStateException();
                    message=parsed.report(worldTvApprovedSources(),snapshot.values())+"\nSüre: "+String.format(Locale.ROOT,"%.2f",(android.os.SystemClock.elapsedRealtime()-started)/1000.0)+" sn";
                }else{
                    runOnUiThread(()->{if(!isFinishing()&&!isDestroyed())result.setText("Kanal adları kataloğu inceleniyor...");});
                    directory=aiDirectorySelect(aiDirectoryMetadata(),parsed);
                }
            }catch(IllegalArgumentException e){title="Komut kontrolü";message=e.getMessage();}
            catch(Exception e){title="Katalog / kayıt incelemesi";message=local?"Kayıtlar okunamadı. Hiçbir değişiklik yapılmadı.":"Kanal meta veri kataloğu okunamadı. İnternet bağlantısını kontrol edip yeniden deneyin. Kanal kayıtları değişmedi.";}
            final CommonAiCommand plan=parsed;final AiDirectoryResult found=directory;
            final String msg=message,heading=title;final double elapsed=(android.os.SystemClock.elapsedRealtime()-started)/1000.0;
            runOnUiThread(()->{
                if(isDestroyed()||isFinishing())return;
                countrySearch.setEnabled(true);download.setEnabled(true);
                if(found!=null){result.setText("Katalog incelemesi: "+found.items.size()+" benzersiz kanal adı • Yalnızca meta veri");showAiDirectory(plan,found,elapsed);return;}
                if(!local)result.setText("Katalog incelemesi tamamlanamadı.");
                String shown=msg;
                if("Hızlı AI • Kayıt incelemesi".equals(heading)&&!sameFolderSnapshot(snapshot))shown="Kayıt listesi işlem sırasında değişti. Komutu tekrar çalıştırın.";
                new android.app.AlertDialog.Builder(this).setTitle(heading).setMessage(shown).setPositiveButton("Tamam",null).show();
            });
        },"DilekciAiDirectory").start();
    }

    private String findCountry(String query){
        String q=normalize(query), country="";int longest=0;
        for(String code:Locale.getISOCountries())for(String name:new String[]{new Locale("",code).getDisplayCountry(new Locale("tr","TR")),new Locale("",code).getDisplayCountry(Locale.ENGLISH)}){String key=normalize(name);if(key.length()>longest&&(" "+q.replaceAll("[^\\p{L}\\p{N}]+"," ")+" ").contains(" "+key+" ")){country=code;longest=key.length();}}
        return country;
    }
    // Country browser: selection uses original folder IDs; stored channels are unchanged.
    private void browserFocus(android.view.View view,boolean focused){
        android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.rgb(30,41,59)); bg.setCornerRadius(dp(5));
        bg.setStroke(dp(3),focused?Color.YELLOW:Color.TRANSPARENT); view.setBackground(bg);
    }
    private boolean countryBrowserPreparing=false;
    private boolean sameFolderSnapshot(Map<String,LinkedHashMap<String,String>> snapshot){
        if(!saved.keySet().equals(snapshot.keySet()))return false;
        for(Map.Entry<String,LinkedHashMap<String,String>> item:snapshot.entrySet())if(saved.get(item.getKey())!=item.getValue())return false;
        return true;
    }
    private void showCountryBrowser(){showCountryBrowser(null);}
    private void showCountryBrowser(String preferredLabel){
        syncWorldTvFoldersIfNeeded();
        if(!storageOK){Toast.makeText(this,"Klasörler okunamadı.",Toast.LENGTH_LONG).show();return;}
        if(countryBrowserPreparing)return;
        // Only copy folder references on the UI thread. Published channel maps are never mutated.
        final LinkedHashMap<String,LinkedHashMap<String,String>> snapshot=new LinkedHashMap<>(saved);
        countryBrowserPreparing=true;
        new Thread(()->{
            try{
                Locale tr=new Locale("tr","TR");
                java.text.Collator collator=java.text.Collator.getInstance(tr);
                Map<String,LinkedHashMap<String,String>> groups=new TreeMap<>((a,b)->{int c=collator.compare(a,b);return c!=0?c:a.compareTo(b);});
                Map<String,ArrayList<String>> groupIds=new HashMap<>();
                Map<String,String> codes=new HashMap<>();
                for(String code:Locale.getISOCountries())codes.put(new Locale("",code).getDisplayCountry(tr),code);
                for(Map.Entry<String,LinkedHashMap<String,String>> entry:snapshot.entrySet()){
                    String label=entry.getKey().replaceFirst(" - [0-9]{2}\\.[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2} - [0-9a-fA-F]{8}$", "");
                    if(label.startsWith("Ülke: "))label=label.substring(6);
                    ArrayList<String> ids=groupIds.computeIfAbsent(label,k->new ArrayList<>());
                    ids.add(entry.getKey());
                    // Reuse single-folder maps; copy only when additional folders share a label.
                    if(ids.size()==1){groups.put(label,entry.getValue());continue;}
                    LinkedHashMap<String,String> group=groups.get(label);
                    if(ids.size()==2){group=new LinkedHashMap<>(group);groups.put(label,group);}
                    for(Map.Entry<String,String> channel:entry.getValue().entrySet())group.putIfAbsent(channel.getKey(),channel.getValue());
                }
                runOnUiThread(()->{
                    countryBrowserPreparing=false;
                    if(isDestroyed()||isFinishing()||!visible)return;
                    if(!storageOK||!sameFolderSnapshot(snapshot)){
                        Toast.makeText(this,"Listeler değişti. Ülkeler ve Kanallar bölümünü tekrar açın.",Toast.LENGTH_SHORT).show();return;
                    }
                    renderCountryBrowser(groups,groupIds,codes,snapshot,preferredLabel);
                });
            }catch(Exception e){
                runOnUiThread(()->{
                    countryBrowserPreparing=false;
                    if(!isDestroyed()&&!isFinishing()&&visible)Toast.makeText(this,"Kanal listesi açılamadı.",Toast.LENGTH_LONG).show();
                });
            }
        },"DilekciCountryBrowser").start();
    }
    private void confirmChannelDelete(String label,List<String> folderIds,Set<String> urls,Map<String,LinkedHashMap<String,String>> snapshot,Runnable after){
        if(ScanService.running||preparingScan){Toast.makeText(this,"Önce taramayı durdurun.",Toast.LENGTH_SHORT).show();return;}
        if(!storageOK||!sameFolderSnapshot(snapshot)){Toast.makeText(this,"Listeler değişti. Pencereyi yeniden açın.",Toast.LENGTH_LONG).show();return;}
        if(urls.isEmpty())return;
        final Set<String> targets=new LinkedHashSet<>(urls);
        final List<String> ids=new ArrayList<>(folderIds);
        new android.app.AlertDialog.Builder(this).setTitle(targets.size()==1?"Kanal silinsin mi?":"Seçilen kanallar silinsin mi?")
            .setMessage(label+" — "+targets.size()+" benzersiz kanal. Yalnızca bu ülke/listenin kayıtlarından silinir. Aynı gruptaki tekrarları da kaldırılır. Klasörler, tarama kuyruğu, raporlar ve dışa aktarılan dosyalar korunur.")
            .setNegativeButton("İptal",null).setPositiveButton("Sil",(d,w)->{
                if(ScanService.running||preparingScan||!storageOK||!sameFolderSnapshot(snapshot)){
                    Toast.makeText(this,"Kayıtlar değişti veya tarama başladı; silme iptal edildi.",Toast.LENGTH_LONG).show();return;
                }
                // Copy affected maps only. Never mutate a map already published to a background worker.
                LinkedHashMap<String,LinkedHashMap<String,String>> original=new LinkedHashMap<>();
                LinkedHashMap<String,LinkedHashMap<String,String>> changed=new LinkedHashMap<>();
                for(String id:ids){
                    LinkedHashMap<String,String> entries=saved.get(id);
                    if(entries==null)continue;
                    boolean hit=false;for(String url:targets)if(entries.containsKey(url)){hit=true;break;}
                    if(!hit)continue;
                    LinkedHashMap<String,String> copy=new LinkedHashMap<>(entries);
                    for(String url:targets)copy.remove(url);
                    original.put(id,entries);changed.put(id,copy);
                }
                if(changed.isEmpty()){Toast.makeText(this,"Silinecek kanal bulunamadı.",Toast.LENGTH_SHORT).show();return;}
                saved.putAll(changed);
                if(!persist()){
                    saved.putAll(original);
                    Toast.makeText(this,"Silme kaydedilemedi; eski kayıtlar korundu.",Toast.LENGTH_LONG).show();return;
                }
                renderFolders();
                Toast.makeText(this,targets.size()+" kanal silindi.",Toast.LENGTH_SHORT).show();
                if(after!=null)after.run();
            }).show();
    }
    private void confirmCountryGroupDelete(Set<String> labels,Map<String,ArrayList<String>> groupIds,Map<String,LinkedHashMap<String,String>> snapshot,Runnable after){
        if(ScanService.running||preparingScan){Toast.makeText(this,"Önce taramayı durdurun.",Toast.LENGTH_SHORT).show();return;}
        if(!storageOK||!sameFolderSnapshot(snapshot)){Toast.makeText(this,"Listeler değişti. Pencereyi yeniden açın.",Toast.LENGTH_LONG).show();return;}
        final Set<String> countries=new LinkedHashSet<>(labels);
        final Set<String> ids=new LinkedHashSet<>();
        for(String label:countries){List<String> group=groupIds.get(label);if(group!=null)ids.addAll(group);}
        if(ids.isEmpty())return;
        long channelCount=0;for(String id:ids){Map<String,String> folder=snapshot.get(id);if(folder!=null)channelCount+=folder.size();}
        String names=countries.size()==1?countries.iterator().next():countries.size()+" ülke/liste grubu";
        new android.app.AlertDialog.Builder(this).setTitle(countries.size()==1?"Ülke/listesi silinsin mi?":"Seçilen ülkeler/listeler silinsin mi?")
            .setMessage(names+" — "+ids.size()+" klasör ve "+channelCount+" kanal kaydı (tekrarlar dahil) silinecek. Diğer ülkeler, tarama kuyruğu, raporlar ve dışa aktarılan M3U dosyaları korunur.")
            .setNegativeButton("İptal",null).setPositiveButton("Sil",(d,w)->{
                if(ScanService.running||preparingScan||!storageOK||!sameFolderSnapshot(snapshot)){
                    Toast.makeText(this,"Kayıtlar değişti veya tarama başladı; silme iptal edildi.",Toast.LENGTH_LONG).show();return;
                }
                LinkedHashMap<String,LinkedHashMap<String,String>> backup=new LinkedHashMap<>(saved);
                for(String id:ids)saved.remove(id);
                if(!persist()){
                    saved.clear();saved.putAll(backup);
                    Toast.makeText(this,"Silme kaydedilemedi; eski kayıtlar korundu.",Toast.LENGTH_LONG).show();return;
                }
                selected.removeAll(ids);renderFolders();
                Toast.makeText(this,countries.size()+" ülke/liste grubu silindi.",Toast.LENGTH_SHORT).show();
                if(after!=null)after.run();
            }).show();
    }
    // Select saved folders for the existing scan flow without changing stored lists.
    private void showScanFolderPicker(Map<String,LinkedHashMap<String,String>> snapshot,Runnable after){
        if(preparingScan){Toast.makeText(this,"Liste hazırlanıyor; lütfen bekleyin.",Toast.LENGTH_SHORT).show();return;}
        if(!storageOK||!sameFolderSnapshot(snapshot)){Toast.makeText(this,"Listeler değişti. Pencereyi yeniden açın.",Toast.LENGTH_LONG).show();return;}
        ArrayList<String> ids=new ArrayList<>(snapshot.keySet());
        if(ids.isEmpty())return;
        String[] titles=new String[ids.size()];boolean[] checked=new boolean[ids.size()];
        for(int i=0;i<ids.size();i++){String id=ids.get(i);titles[i]=id+" ("+snapshot.get(id).size()+" kanal)";checked[i]=selected.contains(id);}
        android.app.AlertDialog picker=new android.app.AlertDialog.Builder(this)
            .setTitle("Tarama için liste seç")
            .setMultiChoiceItems(titles,checked,(d,which,isChecked)->checked[which]=isChecked)
            .setNeutralButton("Tümünü seç",null)
            .setNegativeButton("İptal",null)
            .setPositiveButton("Taramaya gönder",null)
            .create();
        picker.setOnShowListener(d->{
            Button all=picker.getButton(android.app.AlertDialog.BUTTON_NEUTRAL),send=picker.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
            Runnable update=()->{
                int count=0;long channels=0;
                for(int i=0;i<ids.size();i++)if(checked[i]){count++;channels+=snapshot.get(ids.get(i)).size();}
                picker.setTitle(count+" liste | "+channels+" kanal (ham)");
                all.setText(count==ids.size()?"Seçimi kaldır":"Tümünü seç");
                send.setEnabled(count>0);
            };
            picker.getListView().setOnItemClickListener((parent,view,position,id)->{
                checked[position]=picker.getListView().isItemChecked(position);update.run();
            });
            all.setOnClickListener(v->{
                boolean everything=true;for(boolean value:checked)if(!value){everything=false;break;}
                Arrays.fill(checked,!everything);
                for(int i=0;i<checked.length;i++)picker.getListView().setItemChecked(i,checked[i]);
                update.run();
            });
            send.setOnClickListener(v->{
                if(preparingScan||!storageOK||!sameFolderSnapshot(snapshot)){
                    Toast.makeText(this,"Listeler değişti veya liste hazırlanıyor; seçim uygulanmadı.",Toast.LENGTH_LONG).show();return;
                }
                LinkedHashSet<String> next=new LinkedHashSet<>();
                for(int i=0;i<ids.size();i++)if(checked[i])next.add(ids.get(i));
                if(next.isEmpty())return;
                selected.clear();selected.addAll(next);renderFolders();
                boolean active=ScanService.running;
                result.append("\nTarama seçimi hazır. Kalite testini başlatın.");
                picker.dismiss();if(after!=null)after.run();
                if(active)new android.app.AlertDialog.Builder(this).setTitle("Bekleyen kuyruğa ekle")
                    .setMessage("Mevcut tarama kesilmez. Yalnızca erişim ve test izniniz olan, yaşa uygun yayınları ekleyin.")
                    .setNegativeButton("İptal",null).setPositiveButton("Kuyruğa ekle",(confirm,w)->startScan()).show();
            });
            update.run();
        });
        picker.show();
    }
    private void renderCountryBrowser(Map<String,LinkedHashMap<String,String>> groups,Map<String,ArrayList<String>> groupIds,Map<String,String> codes,Map<String,LinkedHashMap<String,String>> snapshot,String preferredLabel){
        if(groups.isEmpty()){new android.app.AlertDialog.Builder(this).setTitle("ÜLKELER VE KANALLAR").setMessage("Kayıtlı kanal yok.").setPositiveButton("Kapat",null).show();return;}
        ArrayList<String> labels=new ArrayList<>(groups.keySet()); ArrayList<String> rows=new ArrayList<>();
        for(String label:labels){String code=codes.get(label),flag="";if(code!=null&&code.length()==2)flag=new String(Character.toChars(0x1F1E6+code.charAt(0)-'A'))+new String(Character.toChars(0x1F1E6+code.charAt(1)-'A'))+" ";rows.add(flag+label+" ("+groups.get(label).size()+")");}
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.HORIZONTAL);body.setBackgroundColor(Color.rgb(15,23,42));body.setPadding(dp(8),dp(8),dp(8),dp(8));
        LinearLayout left=new LinearLayout(this);left.setOrientation(LinearLayout.VERTICAL);body.addView(left,new LinearLayout.LayoutParams(0,-1,2));
        addText(left,"ÜLKELER / LİSTELER",14);
        ListView list=new ListView(this);list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);list.setFocusable(true);list.setFocusableInTouchMode(true);
        final boolean[] countryDeleteMode={false};
        LinkedHashSet<String> checkedCountries=new LinkedHashSet<>();
        ArrayAdapter<String> adapter=new ArrayAdapter<String>(this,android.R.layout.simple_list_item_1,rows){
            @Override public int getViewTypeCount(){return 2;}
            @Override public int getItemViewType(int position){return countryDeleteMode[0]?1:0;}
            @Override public android.view.View getView(int position,android.view.View convertView,android.view.ViewGroup parent){
                TextView row;
                if(countryDeleteMode[0]){
                    CheckedTextView check=convertView instanceof CheckedTextView?(CheckedTextView)convertView:(CheckedTextView)getLayoutInflater().inflate(android.R.layout.simple_list_item_multiple_choice,parent,false);
                    check.setChecked(checkedCountries.contains(labels.get(position)));row=check;
                }else row=(TextView)super.getView(position,convertView instanceof CheckedTextView?null:convertView,parent);
                ArrayList<String> ids=groupIds.get(labels.get(position)); int count=0;
                for(String id:ids)if(selected.contains(id))count++;
                row.setText(rows.get(position)+"  ["+count+"/"+ids.size()+" seçili]");
                row.setTextColor(Color.WHITE);row.setTextSize(14);
                row.setBackgroundColor(Color.rgb(30,41,59));
                return row;
            }
        };
        list.setAdapter(adapter);left.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        android.graphics.drawable.GradientDrawable selector=new android.graphics.drawable.GradientDrawable();
        selector.setColor(Color.TRANSPARENT);selector.setStroke(dp(3),Color.YELLOW);selector.setCornerRadius(dp(4));
        list.setSelector(selector);list.setDrawSelectorOnTop(true);
        Button countryMode=new Button(this);countryMode.setText("SİLME İÇİN ÜLKE SEÇ");countryMode.setTextSize(11);countryMode.setPadding(dp(3),0,dp(3),0);countryMode.setFocusable(true);countryMode.setFocusableInTouchMode(true);
        left.addView(countryMode,new LinearLayout.LayoutParams(-1,dp(36)));
        LinearLayout countryDeleteRow=new LinearLayout(this);countryDeleteRow.setOrientation(LinearLayout.HORIZONTAL);
        left.addView(countryDeleteRow,new LinearLayout.LayoutParams(-1,dp(40)));
        Button countrySingle=new Button(this),countryMulti=new Button(this);
        countrySingle.setText("TEKLİ SİL");countryMulti.setText("ÇOKLU SİL");
        for(Button button:new Button[]{countrySingle,countryMulti}){
            button.setTextSize(11);button.setPadding(dp(2),0,dp(2),0);button.setFocusable(true);button.setFocusableInTouchMode(true);
            countryDeleteRow.addView(button,new LinearLayout.LayoutParams(0,-1,1));
        }
        LinearLayout leftAllRow=new LinearLayout(this);leftAllRow.setOrientation(LinearLayout.HORIZONTAL);
        left.addView(leftAllRow,new LinearLayout.LayoutParams(-1,dp(40)));
        Button countryAll=new Button(this),countryErase=new Button(this);
        countryAll.setText("TÜMÜNÜ SEÇ");countryErase.setText("TÜMÜNÜ SİL");
        for(Button button:new Button[]{countryAll,countryErase}){
            button.setTextSize(10);button.setPadding(dp(2),0,dp(2),0);button.setFocusable(true);button.setFocusableInTouchMode(true);
            leftAllRow.addView(button,new LinearLayout.LayoutParams(0,-1,1));
        }
        TextView countryInfo=addText(left,"OK: Liste seçimi | ←: Silme",12);
        Runnable showCountrySelection=()->{countryInfo.setText(countryDeleteMode[0]?"OK: Ülke seç | "+checkedCountries.size()+" seçili":"OK: Liste seçimi | ←: Silme");countryAll.setText(countryDeleteMode[0]&&checkedCountries.size()==labels.size()?"SEÇİMİ KALDIR":"TÜMÜNÜ SEÇ");};
        countryMode.setOnClickListener(v->{
            countryDeleteMode[0]=!countryDeleteMode[0];checkedCountries.clear();list.clearChoices();
            list.setChoiceMode(countryDeleteMode[0]?ListView.CHOICE_MODE_NONE:ListView.CHOICE_MODE_SINGLE);
            countryMode.setText(countryDeleteMode[0]?"LİSTE SEÇİMİNE DÖN":"SİLME İÇİN ÜLKE SEÇ");
            showCountrySelection.run();adapter.notifyDataSetChanged();list.requestFocus();
        });
        LinearLayout right=new LinearLayout(this);right.setOrientation(LinearLayout.VERTICAL);right.setPadding(dp(8),0,0,0);body.addView(right,new LinearLayout.LayoutParams(0,-1,3));
        TextView heading=addText(right,"KANALLAR",14);
        ListView scroll=new ListView(this);scroll.setFocusable(true);scroll.setFocusableInTouchMode(true);right.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        ArrayList<Map.Entry<String,String>> channelsShown=new ArrayList<>();
        LinkedHashSet<String> checkedChannels=new LinkedHashSet<>();
        LinearLayout deleteRow=new LinearLayout(this);deleteRow.setOrientation(LinearLayout.HORIZONTAL);
        right.addView(deleteRow,new LinearLayout.LayoutParams(-1,dp(40)));
        Button singleDelete=new Button(this),multiDelete=new Button(this);
        singleDelete.setText("TEKLİ SİL");multiDelete.setText("ÇOKLU SİL");
        for(Button button:new Button[]{singleDelete,multiDelete}){
            button.setTextSize(12);button.setPadding(dp(3),0,dp(3),0);button.setFocusable(true);button.setFocusableInTouchMode(true);
            deleteRow.addView(button,new LinearLayout.LayoutParams(0,-1,1));
        }
        LinearLayout rightAllRow=new LinearLayout(this);rightAllRow.setOrientation(LinearLayout.HORIZONTAL);
        right.addView(rightAllRow,new LinearLayout.LayoutParams(-1,dp(40)));
        Button channelAll=new Button(this),channelErase=new Button(this);
        channelAll.setText("TÜMÜNÜ SEÇ");channelErase.setText("TÜMÜNÜ SİL");
        for(Button button:new Button[]{channelAll,channelErase}){
            button.setTextSize(10);button.setPadding(dp(2),0,dp(2),0);button.setFocusable(true);button.setFocusableInTouchMode(true);
            rightAllRow.addView(button,new LinearLayout.LayoutParams(0,-1,1));
        }
        TextView selectionInfo=addText(right,"OK: Kanal seç | 0 kanal seçili",12);
        Runnable showSelection=()->{selectionInfo.setText("OK: Kanal seç | "+checkedChannels.size()+" kanal seçili");channelAll.setText(!channelsShown.isEmpty()&&checkedChannels.size()==channelsShown.size()?"SEÇİMİ KALDIR":"TÜMÜNÜ SEÇ");channelAll.setEnabled(!channelsShown.isEmpty());channelErase.setEnabled(!channelsShown.isEmpty());};
        BaseAdapter channelAdapter=new BaseAdapter(){
            public int getCount(){return channelsShown.size();}
            public Object getItem(int p){return channelName(channelsShown.get(p).getValue());}
            public long getItemId(int p){return p;}
            public android.view.View getView(int p,android.view.View old,android.view.ViewGroup parent){
                CheckedTextView row=old instanceof CheckedTextView?(CheckedTextView)old:(CheckedTextView)getLayoutInflater().inflate(android.R.layout.simple_list_item_multiple_choice,parent,false);
                Map.Entry<String,String> channel=channelsShown.get(p);
                row.setTextColor(Color.WHITE);row.setTextSize(14);row.setPadding(dp(10),dp(8),dp(10),dp(8));
                row.setText((p+1)+". "+channelName(channel.getValue()));row.setChecked(checkedChannels.contains(channel.getKey()));
                return row;
            }
        };scroll.setAdapter(channelAdapter);
        final int[] current={-1};
        java.util.function.IntConsumer display=index->{
            if(index<0||index>=labels.size()||current[0]==index)return;
            current[0]=index;String label=labels.get(index);Map<String,String> channels=groups.get(label);
            heading.setText(label+" — "+channels.size()+" kayıt");checkedChannels.clear();
            channelsShown.clear();channelsShown.addAll(channels.entrySet());showSelection.run();
            channelAdapter.notifyDataSetChanged();scroll.setSelection(0);if(!countryDeleteMode[0])list.setItemChecked(index,true);
        };
        scroll.setOnItemClickListener((parent,view,position,id)->{
            if(position<0||position>=channelsShown.size())return;
            String url=channelsShown.get(position).getKey();
            if(!checkedChannels.add(url))checkedChannels.remove(url);
            if(view instanceof CheckedTextView)((CheckedTextView)view).setChecked(checkedChannels.contains(url));
            showSelection.run();
        });
        list.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onItemSelected(android.widget.AdapterView<?> parent,android.view.View view,int position,long id){display.accept(position);}public void onNothingSelected(android.widget.AdapterView<?> parent){}});
        final android.app.AlertDialog[] browser={null};
        java.util.function.IntConsumer requestChannelDelete=minimum->{
            if(current[0]<0||current[0]>=labels.size())return;
            if(minimum==1&&checkedChannels.size()!=1){Toast.makeText(this,"Tekli silme için bir kanal seçin.",Toast.LENGTH_SHORT).show();return;}
            if(minimum==2&&checkedChannels.size()<2){Toast.makeText(this,"Çoklu silme için en az iki kanal seçin.",Toast.LENGTH_SHORT).show();return;}
            String label=labels.get(current[0]);
            confirmChannelDelete(label,groupIds.get(label),checkedChannels,snapshot,()->{
                if(browser[0]!=null)browser[0].dismiss();showCountryBrowser(label);
            });
        };
        singleDelete.setOnClickListener(v->requestChannelDelete.accept(1));multiDelete.setOnClickListener(v->requestChannelDelete.accept(2));
        java.util.function.IntConsumer requestCountryDelete=minimum->{
            if(!countryDeleteMode[0]){
                Toast.makeText(this,"Önce silme için ülke seçin.",Toast.LENGTH_SHORT).show();countryMode.performClick();return;
            }
            if(minimum==1&&checkedCountries.size()!=1){Toast.makeText(this,"Tekli silme için bir ülke/listesi seçin.",Toast.LENGTH_SHORT).show();return;}
            if(minimum==2&&checkedCountries.size()<2){Toast.makeText(this,"Çoklu silme için en az iki ülke/listesi seçin.",Toast.LENGTH_SHORT).show();return;}
            String nextLabel=current[0]>=0&&current[0]<labels.size()&&!checkedCountries.contains(labels.get(current[0]))?labels.get(current[0]):null;
            confirmCountryGroupDelete(checkedCountries,groupIds,snapshot,()->{
                if(browser[0]!=null)browser[0].dismiss();showCountryBrowser(nextLabel);
            });
        };
        countrySingle.setOnClickListener(v->requestCountryDelete.accept(1));countryMulti.setOnClickListener(v->requestCountryDelete.accept(2));
        countryAll.setOnClickListener(v->{
            if(!countryDeleteMode[0])countryMode.performClick();
            boolean all=checkedCountries.size()==labels.size();checkedCountries.clear();
            if(!all)checkedCountries.addAll(labels);
            showCountrySelection.run();adapter.notifyDataSetChanged();countryAll.requestFocus();
        });
        countryErase.setOnClickListener(v->confirmCountryGroupDelete(new LinkedHashSet<>(labels),groupIds,snapshot,()->{
            if(browser[0]!=null)browser[0].dismiss();showCountryBrowser();
        }));
        channelAll.setOnClickListener(v->{
            boolean all=checkedChannels.size()==channelsShown.size();checkedChannels.clear();
            if(!all)for(Map.Entry<String,String> channel:channelsShown)checkedChannels.add(channel.getKey());
            showSelection.run();channelAdapter.notifyDataSetChanged();
        });
        channelErase.setOnClickListener(v->{
            if(current[0]<0||current[0]>=labels.size())return;
            String label=labels.get(current[0]);
            confirmChannelDelete(label,groupIds.get(label),new LinkedHashSet<>(groups.get(label).keySet()),snapshot,()->{
                if(browser[0]!=null)browser[0].dismiss();showCountryBrowser(label);
            });
        });
        list.setOnItemClickListener((parent,view,position,id)->{
            display.accept(position);
            if(countryDeleteMode[0]){
                String label=labels.get(position);
                if(!checkedCountries.add(label))checkedCountries.remove(label);
                if(view instanceof CheckedTextView)((CheckedTextView)view).setChecked(checkedCountries.contains(label));
                showCountrySelection.run();return;
            }
            ArrayList<String> ids=groupIds.get(labels.get(position));
            String[] titles=new String[ids.size()];boolean[] checks=new boolean[ids.size()];
            for(int i=0;i<ids.size();i++){String folderId=ids.get(i);Map<String,String> entries=saved.get(folderId);if(entries==null){Toast.makeText(this,"Liste değişti. Pencereyi kapatıp yeniden açın.",Toast.LENGTH_SHORT).show();return;}titles[i]=folderId+" ("+entries.size()+")";checks[i]=selected.contains(folderId);}
            new android.app.AlertDialog.Builder(this).setTitle(labels.get(position)+" — Liste seçimi")
                .setMultiChoiceItems(titles,checks,(d,which,checked)->checks[which]=checked)
                .setNeutralButton("Seçilenleri sil",(d,w)->{Set<String> remove=new LinkedHashSet<>();for(int i=0;i<ids.size();i++)if(checks[i])remove.add(ids.get(i));confirmDelete(remove,()->{if(browser[0]!=null)browser[0].dismiss();showCountryBrowser();});})
                .setNegativeButton("İptal",null)
                .setPositiveButton("Uygula",(d,w)->{for(int i=0;i<ids.size();i++){if(checks[i])selected.add(ids.get(i));else selected.remove(ids.get(i));}renderFolders();adapter.notifyDataSetChanged();})
                .show();
        });
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("ÜLKELER VE KANALLAR").setView(body).setNeutralButton("Taramaya gönder",null).setPositiveButton("Kapat",null).create();browser[0]=dialog;dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*.88f),(int)(getResources().getDisplayMetrics().heightPixels*.82f));
        Button close=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);close.setFocusable(true);close.setFocusableInTouchMode(true);close.setTextColor(Color.WHITE);
        Button scanPick=dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL);scanPick.setFocusable(true);scanPick.setFocusableInTouchMode(true);
        scanPick.setOnClickListener(v->showScanFolderPicker(snapshot,dialog::dismiss));
        for(android.view.View view:new android.view.View[]{list,countryMode,countrySingle,countryMulti,countryAll,countryErase,scroll,singleDelete,multiDelete,channelAll,channelErase,scanPick,close}){browserFocus(view,false);if(view instanceof Button)((Button)view).setTextColor(Color.WHITE);view.setOnFocusChangeListener((v,focused)->browserFocus(v,focused));}
        list.setOnKeyListener((v,key,event)->{
            if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;
            if(key==android.view.KeyEvent.KEYCODE_DPAD_RIGHT){scroll.requestFocus();return true;}
            if(key==android.view.KeyEvent.KEYCODE_DPAD_LEFT||(key==android.view.KeyEvent.KEYCODE_DPAD_DOWN&&list.getSelectedItemPosition()==labels.size()-1)){countryMode.requestFocus();return true;}
            return false;
        });
        countryMode.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_UP:case android.view.KeyEvent.KEYCODE_DPAD_LEFT:list.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:scroll.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:countrySingle.requestFocus();return true;default:return false;}});
        countrySingle.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_LEFT:case android.view.KeyEvent.KEYCODE_DPAD_UP:countryMode.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:countryMulti.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:countryAll.requestFocus();return true;default:return false;}});
        countryMulti.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_LEFT:countrySingle.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_UP:countryMode.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:singleDelete.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:countryErase.requestFocus();return true;default:return false;}});
        scroll.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_LEFT:list.requestFocus();list.setSelection(current[0]);return true;case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:singleDelete.requestFocus();return true;default:return false;}});
        singleDelete.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_LEFT:case android.view.KeyEvent.KEYCODE_DPAD_UP:scroll.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:multiDelete.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:channelAll.requestFocus();return true;default:return false;}});
        multiDelete.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_LEFT:singleDelete.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_UP:scroll.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:close.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:channelErase.requestFocus();return true;default:return false;}});
        countryAll.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_UP:countrySingle.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:scanPick.requestFocus();return true;default:return false;}});
        countryErase.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_UP:countryMulti.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:scanPick.requestFocus();return true;default:return false;}});
        channelAll.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_UP:singleDelete.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:close.requestFocus();return true;default:return false;}});
        channelErase.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_UP:multiDelete.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_DOWN:close.requestFocus();return true;default:return false;}});
        scanPick.setOnKeyListener((v,key,event)->{if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;switch(key){case android.view.KeyEvent.KEYCODE_DPAD_UP:countrySingle.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_LEFT:multiDelete.requestFocus();return true;case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:case android.view.KeyEvent.KEYCODE_DPAD_DOWN:close.requestFocus();return true;default:return false;}});
        close.setOnKeyListener((v,key,event)->{if(event.getAction()==android.view.KeyEvent.ACTION_DOWN&&key==android.view.KeyEvent.KEYCODE_DPAD_LEFT){scanPick.requestFocus();return true;}return false;});
        int initial=preferredLabel==null?0:labels.indexOf(preferredLabel);if(initial<0)initial=0;
        display.accept(initial);list.requestFocus();list.setSelection(initial);
    }
    // Local reports may include bounded diagnostic details; sharing remains aggregate-only.
    private static final String LOCAL_DIAGNOSTIC_HEADER="\n\nKANAL BAZLI HATA TEŞHİSİ (yerel)";
    private String reportDiagnosticText(String value,int max){
        if(value==null||value.trim().isEmpty())return "Ayrıntı kaydedilmemiş";
        String clean=value.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}]"," ").trim();
        return clean.length()>max?clean.substring(0,max):clean;
    }
    // Display existing measurements and documented error classes; never change the test result.
    private static String reportMeasuredResolution(String result,int width,int height){
        String measured="Ölçülen çözünürlük: "+(width>0?String.valueOf(width):"?")+" × "+(height>0?String.valueOf(height):"?")+" piksel.";
        if("low".equals(result)){
            if(height>0&&height<720) return measured+" Kaydedilen yükseklik 720 piksel eşiğinin altında.";
            if(width>0&&height>=720) return measured+" Yükseklik eşiği karşılanıyor; düşük kalite nedeni ayrıca belirlenemedi.";
            return measured+" Tam ölçüm yok; düşük kalite nedeni kesinleşmedi.";
        }
        return width>0&&height>0?measured:measured+" Tam ölçüm kaydedilmemiş.";
    }
    private static String reportMediaErrorClass(String detail){
        if(detail==null)return "";
        java.util.regex.Matcher code=java.util.regex.Pattern.compile("MediaPlayer what=(-?\\d+) extra=(-?\\d+)").matcher(detail);
        if(!code.find())return "";
        String extra=code.group(2);
        String reason;
        switch(extra){
            case "-1004": reason="Dosya/ağ giriş-çıkış hatası";break;
            case "-1007": reason="Geçersiz medya biçimi veya bit akışı";break;
            case "-1010": reason="Medya özelliği desteklenmiyor";break;
            case "-110": reason="Oynatıcı işlemi zaman aşımı";break;
            default: reason="Ayrıntılı hata sınıfı belirlenemedi";break;
        }
        return "Android hata sınıfı: "+reason+" ("+extra+"); kesin neden tek başına bu kodla belirlenemez.";
    }
    private String localReportDiagnostics(ScanStore store){
        StringBuilder out=new StringBuilder(LOCAL_DIAGNOSTIC_HEADER);
        int count=0,bytes=0;
        try(android.database.Cursor rows=store.getReadableDatabase().rawQuery(
            "SELECT name,result,detail,COALESCE(width,0),COALESCE(height,0) FROM queue WHERE result IS NOT NULL AND NOT "+
            "((result='strict_ok' AND COALESCE(height,0)>=720 AND COALESCE(width,0)>0) OR (result='ok' AND COALESCE(height,0)>=720)) "+
            "ORDER BY CASE WHEN result='unverified' THEN 0 ELSE 1 END,id LIMIT 21",null)){
            while(rows.moveToNext()){
                String result=rows.getString(1),detail=rows.getString(2);
                String errorClass=reportMediaErrorClass(detail);
                String line="\n• "+reportDiagnosticText(rows.getString(0),100)+" — "+reportDiagnosticText(result,32)+
                    "\n  "+reportDiagnosticText(detail,300)+
                    "\n  "+reportMeasuredResolution(result,rows.getInt(3),rows.getInt(4))+
                    (errorClass.isEmpty()?"":"\n  "+errorClass);
                int size=line.getBytes(StandardCharsets.UTF_8).length;
                if(count>=20||bytes+size>11000){
                    out.append("\nDiğer ayrıntılar SQLite kayıtlarında korunur (rapor gösterim sınırı).");break;
                }
                out.append(line);bytes+=size;count++;
            }
        }
        return count==0?"":out.toString();
    }
    private String aggregateReportOnly(String report){
        int i=report.indexOf(LOCAL_DIAGNOSTIC_HEADER);
        return i<0?report:report.substring(0,i);
    }
    private File scanReportDirectory(){return new File(getFilesDir(),"scan_reports_v10");}
    private String readScanReport(){
        try(ScanStore store=new ScanStore(this);
            android.database.Cursor c=store.getReadableDatabase().rawQuery(
                "SELECT j.total,j.done,j.exported,COUNT(q.id),"+
                "COALESCE(SUM(CASE WHEN q.result='strict_ok' AND q.height>=720 AND q.width>0 THEN 1 ELSE 0 END),0),"+
                "COALESCE(SUM(CASE WHEN q.result='low' OR (q.result='ok' AND COALESCE(q.height,0)<720) THEN 1 ELSE 0 END),0),"+
                "COALESCE(SUM(CASE WHEN q.result='error' THEN 1 ELSE 0 END),0),"+
                "COALESCE(SUM(CASE WHEN q.result='stalled' THEN 1 ELSE 0 END),0),"+
                "COALESCE(SUM(CASE WHEN q.result='timeout' THEN 1 ELSE 0 END),0),"+
                "COALESCE(SUM(CASE WHEN q.result='system_deferred' THEN 1 ELSE 0 END),0),"+
                "COALESCE(SUM(CASE WHEN q.result='ok' AND q.height>=720 THEN 1 ELSE 0 END),0),"+
                "COALESCE(SUM(CASE WHEN q.result='unverified' OR (q.result='strict_ok' AND (COALESCE(q.height,0)<720 OR COALESCE(q.width,0)<=0)) THEN 1 ELSE 0 END),0) "+
                "FROM job j LEFT JOIN queue q ON q.result IS NOT NULL WHERE j.id=1 GROUP BY j.id",null)){
            if(!c.moveToFirst())return null;
            int total=c.getInt(0),done=c.getInt(1),exported=c.getInt(2),recorded=c.getInt(3);
            int passed=c.getInt(4),low=c.getInt(5),errors=c.getInt(6),stalled=c.getInt(7),timeout=c.getInt(8),system=c.getInt(9);
            int legacy=c.getInt(10),unverified=c.getInt(11);
            int other=Math.max(0,recorded-passed-low-errors-stalled-timeout-system-legacy-unverified);
            String state=done>=total?(exported!=0?"Tamamlandı / dışa aktarma noktası işlendi":"Tamamlandı / M3U kaydı bekliyor"):(ScanService.running?"Tarama sürüyor":"Durduruldu / devam edilebilir");
            return "DİLEKÇİ IPTV SCANNER AI PRO — TARAMA RAPORU\n"+
                new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss",Locale.ROOT).format(new Date())+"\n"+
                "Durum: "+state+"\n\n"+
                "Toplam kanal : "+total+"\nTaranan : "+done+"\nKalan : "+Math.max(0,total-done)+
                "\nİlerleme : %"+(total>0?Math.min(100,100L*done/total):0)+"\n\n"+
                "Sıkı testi geçen (ham) : "+passed+"\nEski test başarılı : "+legacy+"\nGörüntü doğrulanamadı : "+unverified+"\nDüşük kalite : "+low+"\nAçılmayan / hata : "+errors+
                "\nTakılan : "+stalled+"\nZaman aşımı : "+timeout+"\nSistem hatası : "+system+"\nDiğer : "+other+
                "\n\nSQLite kayıt sayısı : "+recorded+
                (recorded==done?"\nSayaç tutarlılığı : Uyumlu":"\nSayaç tutarlılığı : Kontrol gerekli")+
                "\n\nNot: Eski başarılı kayıtlar sıkı teste dahil değildir. Görüntü doğrulaması olmayan kayıtlar yeni başarı listesine alınmaz. Ham sayılar tekrar ayıklaması sonrası M3U sayısından farklı olabilir."+
                (done>=total&&!ScanService.running?localReportDiagnostics(store):"");
        }catch(Exception e){throw new IllegalStateException("SQLite raporu okunamadı",e);}
    }
    private File saveScanReport(String report)throws IOException{
        File dir=scanReportDirectory();
        if(!dir.isDirectory()&&!dir.mkdirs()&&!dir.isDirectory())throw new IOException("Rapor klasörü açılamadı");
        File dest=new File(dir,"rapor_"+System.currentTimeMillis()+"_"+UUID.randomUUID().toString().substring(0,8)+".txt");
        android.util.AtomicFile file=new android.util.AtomicFile(dest);
        FileOutputStream out=null;
        try{out=file.startWrite();out.write(report.getBytes(StandardCharsets.UTF_8));file.finishWrite(out);out=null;return dest;}
        catch(IOException|RuntimeException e){if(out!=null)file.failWrite(out);throw e;}
    }
    private boolean isSavedScanReport(File file)throws IOException{
        return file!=null&&file.getCanonicalFile().getParentFile().equals(scanReportDirectory().getCanonicalFile())&&
            file.getName().startsWith("rapor_")&&file.getName().endsWith(".txt")&&file.isFile();
    }
    private String savedScanReportText(File file)throws IOException{
        if(!isSavedScanReport(file))throw new IOException("Rapor bulunamadı");
        try(InputStream in=new FileInputStream(file)){return new String(bounded(in,16384),StandardCharsets.UTF_8);}
    }
    private File[] listSavedScanReports(){
        File[] files=scanReportDirectory().listFiles((dir,name)->name.startsWith("rapor_")&&name.endsWith(".txt"));
        if(files==null)return new File[0];
        Arrays.sort(files,Comparator.comparingLong(File::lastModified).reversed().thenComparing(File::getName));
        return files;
    }
    private String[] scanReportNames(File[] files){
        String[] names=new String[files.length];
        java.text.SimpleDateFormat date=new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss",Locale.ROOT);
        for(int i=0;i<files.length;i++)names[i]=date.format(new Date(files[i].lastModified()))+" — Rapor "+(i+1);
        return names;
    }
    private boolean focusReportRow(Button[] row,int preferred){
        int start=Math.max(0,Math.min(preferred,row.length-1));
        for(int offset=0;offset<row.length;offset++){
            int left=start-offset,right=start+offset;
            if(left>=0&&row[left].isEnabled()&&row[left].requestFocus())return true;
            if(right<row.length&&right!=left&&row[right].isEnabled()&&row[right].requestFocus())return true;
        }
        return false;
    }
    private void showReportDeletePicker(boolean multiple,File current,java.util.function.Consumer<List<File>> after){
        File[] files=listSavedScanReports();
        if(files.length==0){Toast.makeText(this,"Kayıtlı rapor yok. Önce KAYDET düğmesini kullanın.",Toast.LENGTH_LONG).show();return;}
        if(multiple&&files.length<2){Toast.makeText(this,"Çoklu silme için en az iki kayıtlı rapor gerekir.",Toast.LENGTH_SHORT).show();return;}
        String[] names=scanReportNames(files);
        boolean[] checked=new boolean[files.length];
        int initial=-1;
        if(!multiple&&current!=null)for(int i=0;i<files.length;i++)if(files[i].equals(current)){initial=i;checked[i]=true;break;}
        android.app.AlertDialog.Builder builder=new android.app.AlertDialog.Builder(this).setTitle(multiple?"SİLİNECEK RAPORLARI SEÇ":"SİLİNECEK RAPORU SEÇ");
        if(multiple)builder.setMultiChoiceItems(names,checked,(d,which,value)->checked[which]=value);
        else builder.setSingleChoiceItems(names,initial,(d,which)->{Arrays.fill(checked,false);checked[which]=true;});
        android.app.AlertDialog picker=builder.setNegativeButton("İptal",null).setPositiveButton("Devam",null).create();
        picker.show();
        ListView list=picker.getListView();
        Button proceed=picker.getButton(android.app.AlertDialog.BUTTON_POSITIVE),cancel=picker.getButton(android.app.AlertDialog.BUTTON_NEGATIVE);
        for(Button button:new Button[]{proceed,cancel}){
            button.setFocusable(true);button.setFocusableInTouchMode(true);button.setTextColor(Color.WHITE);browserFocus(button,false);
            button.setOnFocusChangeListener((v,focused)->browserFocus(v,focused));
            button.setOnKeyListener((v,key,event)->{
                if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;
                if(key==android.view.KeyEvent.KEYCODE_DPAD_UP){list.requestFocus();return true;}
                if(key==android.view.KeyEvent.KEYCODE_DPAD_LEFT||key==android.view.KeyEvent.KEYCODE_DPAD_RIGHT){(button==proceed?cancel:proceed).requestFocus();return true;}
                return false;
            });
        }
        list.setFocusable(true);list.setFocusableInTouchMode(true);
        list.setOnKeyListener((v,key,event)->{
            if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;
            if(key==android.view.KeyEvent.KEYCODE_DPAD_RIGHT||(key==android.view.KeyEvent.KEYCODE_DPAD_DOWN&&list.getSelectedItemPosition()==files.length-1)){proceed.requestFocus();return true;}
            return false;
        });
        proceed.setOnClickListener(v->{
            ArrayList<File> targets=new ArrayList<>();
            for(int i=0;i<files.length;i++)if(checked[i])targets.add(files[i]);
            if((!multiple&&targets.size()!=1)||(multiple&&targets.size()<2)){
                Toast.makeText(this,multiple?"En az iki rapor seçin.":"Bir rapor seçin.",Toast.LENGTH_SHORT).show();return;
            }
            picker.dismiss();after.accept(targets);
        });
        list.requestFocus();list.setSelection(Math.max(0,initial));
    }
    // Report analysis is read-only. Only validated numeric aggregates leave the app.
    private boolean aiReportBusy=false;
    private LinkedHashMap<String,Integer> aiReportCounts(String report)throws IOException{
        String[] keys={"Toplam kanal","Taranan","Kalan","Sıkı testi geçen (ham)","Eski test başarılı","Görüntü doğrulanamadı","Kaliteyi geçen (ham)","Düşük kalite","Açılmayan / hata","Takılan","Zaman aşımı","Sistem hatası","Diğer","SQLite kayıt sayısı"};
        Set<String> allowed=new HashSet<>(Arrays.asList(keys));
        LinkedHashMap<String,Integer> counts=new LinkedHashMap<>();
        for(String line:report.split("\\r?\\n")){
            int sep=line.indexOf(" : ");if(sep<0)continue;
            String label=line.substring(0,sep),value=line.substring(sep+3).trim();
            if(!allowed.contains(label))continue;
            if(counts.containsKey(label)||!value.matches("[0-9]{1,9}"))throw new IOException("Rapor sayı biçimi");
            counts.put(label,Integer.parseInt(value));
        }
        boolean modern=counts.containsKey("Sıkı testi geçen (ham)");
        if(modern==counts.containsKey("Kaliteyi geçen (ham)"))throw new IOException("Rapor başarı sayacı biçimi");
        if(!modern&&(counts.containsKey("Eski test başarılı")||counts.containsKey("Görüntü doğrulanamadı")))throw new IOException("Karışık rapor biçimi");
        LinkedHashMap<String,Integer> ordered=new LinkedHashMap<>();
        for(String key:keys){
            if(modern&&key.equals("Kaliteyi geçen (ham)"))continue;
            if(!modern&&(key.equals("Sıkı testi geçen (ham)")||key.equals("Eski test başarılı")||key.equals("Görüntü doğrulanamadı")))continue;
            if(!counts.containsKey(key))throw new IOException("Eksik rapor sayacı");
            ordered.put(key,counts.get(key));
        }
        return ordered;
    }
    private String localAiReportSummary(Map<String,Integer> c){
        boolean modern=c.containsKey("Sıkı testi geçen (ham)");
        int total=c.get("Toplam kanal"),done=c.get("Taranan"),passed=c.get(modern?"Sıkı testi geçen (ham)":"Kaliteyi geçen (ham)"),recorded=c.get("SQLite kayıt sayısı");
        long classified=(long)passed+c.getOrDefault("Eski test başarılı",0)+c.getOrDefault("Görüntü doğrulanamadı",0)+c.get("Düşük kalite")+c.get("Açılmayan / hata")+c.get("Takılan")+c.get("Zaman aşımı")+c.get("Sistem hatası")+c.get("Diğer");
        boolean consistent=done<=total&&recorded==done&&classified==recorded&&c.get("Kalan")==Math.max(0,total-done);
        StringBuilder summary=new StringBuilder("SAYISAL KONTROL\n");
        summary.append("İlerleme: ").append(total>0?String.format(Locale.ROOT,"%.1f%%",100.0*done/total):"Veri yok").append('\n');
        summary.append(modern?"Sıkı testi geçme oranı (taranan): ":"Eski kalite testi geçme oranı (taranan): ").append(done>0?String.format(Locale.ROOT,"%.1f%%",100.0*passed/done):"Veri yok").append('\n');
        summary.append("SQLite sayaçları: ").append(consistent?"Uyumlu":"Kontrol gerekli").append('\n');
        if(modern){
            summary.append("Eski test başarılı: ").append(c.get("Eski test başarılı")).append('\n');
            summary.append("Görüntü doğrulanamadı: ").append(c.get("Görüntü doğrulanamadı")).append('\n');
        }else summary.append("Eski rapor biçimi: sıkı test ve görüntü doğrulama ayrımı mevcut değil.\n");
        if(c.get("Sistem hatası")>0)summary.append("Sistem hatası kaydı var; nedenini belirlemek için cihaz hata günlüğü gerekir.\n");
        if(c.get("Zaman aşımı")>0||c.get("Takılan")>0)summary.append("Zaman aşımı veya takılma kaydı var; tek başına ağ ya da RAM arızasını kanıtlamaz.\n");
        if(done<total)summary.append("Tarama henüz tamamlanmamış; kalan kanallar değerlendirilmiyor.\n");
        return summary.toString().trim();
    }
    private String askAiReport(Map<String,Integer> counts,AiConnection connection)throws Exception{
        JSONArray models=aiRequest("/v1/models",null,connection).getJSONArray("data");
        if(models.length()==0)throw new IOException("Sunucu erişilebilir fakat model yüklü değil.");
        String model=models.getJSONObject(0).getString("id");
        boolean modern=counts.containsKey("Sıkı testi geçen (ham)");
        int passed=counts.get(modern?"Sıkı testi geçen (ham)":"Kaliteyi geçen (ham)");
        String numeric="Toplam="+counts.get("Toplam kanal")+", taranan="+counts.get("Taranan")+", "+(modern?"sıkı başarı":"eski kalite başarısı")+"="+passed+", sistem hatası="+counts.get("Sistem hatası")+", zaman aşımı="+counts.get("Zaman aşımı")+", takılan="+counts.get("Takılan");
        if(modern)numeric+=", görüntü doğrulanamadı="+counts.get("Görüntü doğrulanamadı");
        JSONArray messages=new JSONArray();
        messages.put(new JSONObject().put("role","system").put("content","Türkçe iki kısa cümleyle sayıları yorumla. Ölçülmeyen nedenleri kesinleştirme."));
        messages.put(new JSONObject().put("role","user").put("content",numeric));
        JSONObject payload=new JSONObject().put("model",model).put("messages",messages).put("temperature",0).put("max_tokens",48).put("stream",false);
        String answer=aiRequest("/v1/chat/completions",payload,connection,180000).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content").trim();
        if(answer.isEmpty())throw new IOException("Boş AI yanıtı");
        return answer.length()>4000?answer.substring(0,4000):answer;
    }
    private void showAiReportAnalysis(String report){
        if(aiReportBusy){Toast.makeText(this,"AI analizi zaten sürüyor.",Toast.LENGTH_SHORT).show();return;}
        final LinkedHashMap<String,Integer> counts;
        try{counts=aiReportCounts(report);}catch(Exception e){Toast.makeText(this,"Rapor sayaçları okunamadı.",Toast.LENGTH_SHORT).show();return;}
        String local=localAiReportSummary(counts);
        final AiConnection connection=aiConnection;
        final String key=connection.key;
        ScrollView scroll=new ScrollView(this);scroll.setFocusable(true);scroll.setFocusableInTouchMode(true);
        scroll.setBackgroundColor(Color.rgb(15,23,42));scroll.setFillViewport(true);
        TextView text=new TextView(this);text.setTextColor(Color.WHITE);text.setTextSize(15);text.setPadding(dp(16),dp(12),dp(16),dp(12));
        text.setText(local+(key.isEmpty()?"\n\nPocketPal kapalı. AI AYARLARI bölümünden etkinleştirebilirsiniz.":"\n\nPocketPal analizi hazırlanıyor..."));
        scroll.addView(text,new ScrollView.LayoutParams(-1,-2));
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("AI TARAMA ANALİZİ")
            .setView(scroll).setPositiveButton("Kapat",null).create();
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*.86f),(int)(getResources().getDisplayMetrics().heightPixels*.78f));
        Button close=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
        close.setFocusable(true);close.setFocusableInTouchMode(true);close.setTextColor(Color.WHITE);browserFocus(close,false);
        close.setOnFocusChangeListener((v,focused)->browserFocus(v,focused));
        scroll.setOnKeyListener((v,keyCode,event)->{
            if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;
            if(keyCode==android.view.KeyEvent.KEYCODE_DPAD_RIGHT||(keyCode==android.view.KeyEvent.KEYCODE_DPAD_DOWN&&!scroll.canScrollVertically(1))){close.requestFocus();return true;}
            return false;
        });
        close.setOnKeyListener((v,keyCode,event)->{
            if(event.getAction()==android.view.KeyEvent.ACTION_DOWN&&(keyCode==android.view.KeyEvent.KEYCODE_DPAD_UP||keyCode==android.view.KeyEvent.KEYCODE_DPAD_LEFT)){scroll.requestFocus();return true;}return false;
        });
        scroll.requestFocus();
        if(key.isEmpty())return;
        aiReportBusy=true;
        new Thread(()->{
            String analysis;
            long started=android.os.SystemClock.elapsedRealtime();
            try{analysis="\n\nPOCKETPAL AI YORUMU (öneri, kesin teşhis değil)\n"+askAiReport(counts,connection);}
            catch(Exception e){
                String detail=aiError(e), raw=e.getMessage();
                if(raw!=null){String lower=raw.toLowerCase(Locale.ROOT);
                    if(lower.contains("unexpected end")||lower.contains("premature eof"))detail+=" - Yanıt tamamlanmadan bağlantı kapandı.";
                    else if(lower.contains("connection reset"))detail+=" - Bağlantı sıfırlandı.";
                    else if(lower.contains("broken pipe"))detail+=" - Gönderim sırasında bağlantı kesildi.";
                    else if(raw.equals("Boş AI yanıtı")||raw.equals("Boyut sınırı"))detail+=" - "+raw;
                }
                analysis="\n\nAI analizi alınamadı: "+detail+"\nSayısal kontrol yukarıda kullanılabilir.";
            }
            analysis+="\nAI işlem süresi: "+String.format(Locale.ROOT,"%.1f sn",(android.os.SystemClock.elapsedRealtime()-started)/1000.0);
            final String message=local+analysis;
            runOnUiThread(()->{
                aiReportBusy=false;
                if(!isDestroyed()&&!isFinishing()&&dialog.isShowing())text.setText(message);
            });
        },"DilekciAiReport").start();
    }
    private void showScanReport(){
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(8),dp(8),dp(8),dp(8));body.setBackgroundColor(Color.rgb(15,23,42));
        TextView header=addText(body,"Güncel SQLite sonuçları",14);
        ScrollView scroll=new ScrollView(this);scroll.setFocusable(true);scroll.setFocusableInTouchMode(true);scroll.setFillViewport(true);scroll.setMinimumHeight(dp(120));
        TextView table=new TextView(this);table.setTextColor(Color.WHITE);table.setTextSize(15);table.setPadding(dp(10),dp(8),dp(10),dp(8));
        scroll.addView(table,new ScrollView.LayoutParams(-1,-2));body.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout row1=new LinearLayout(this),row2=new LinearLayout(this);
        body.addView(row1,new LinearLayout.LayoutParams(-1,dp(44)));body.addView(row2,new LinearLayout.LayoutParams(-1,dp(44)));
        Button refresh=new Button(this),save=new Button(this),history=new Button(this),aiAnalyze=new Button(this),removeOne=new Button(this),removeMany=new Button(this),send=new Button(this),research=new Button(this);
        Button[] buttons={refresh,save,history,aiAnalyze,removeOne,removeMany,send,research};
        String[] labels={"GÜNCELLE","KAYDET","KAYITLAR","AI ANALİZ","TEKLİ SİL","ÇOKLU SİL","GÖNDER","ARAŞTIRMA"};
        for(int i=0;i<buttons.length;i++){
            Button button=buttons[i];button.setText(labels[i]);button.setTextSize(12);button.setMaxLines(2);
            button.setPadding(dp(3),0,dp(3),0);button.setFocusable(true);button.setFocusableInTouchMode(true);
            (i<4?row1:row2).addView(button,new LinearLayout.LayoutParams(0,-1,1));
        }
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("TARAMA SONUÇ ÇİZELGESİ").setView(body).setPositiveButton("Kapat",null).create();
        final String[] shown={null};final File[] chosen={null};final boolean[] busy={false};
        Runnable updateButtons=()->{
            refresh.setEnabled(!busy[0]);history.setEnabled(!busy[0]);research.setEnabled(!busy[0]);
            save.setEnabled(!busy[0]&&shown[0]!=null&&chosen[0]==null);
            removeOne.setEnabled(!busy[0]);removeMany.setEnabled(!busy[0]);send.setEnabled(!busy[0]&&shown[0]!=null);aiAnalyze.setEnabled(!busy[0]&&shown[0]!=null);
        };
        java.util.function.Consumer<File> load=file->{
            if(busy[0])return;
            busy[0]=true;shown[0]=null;chosen[0]=null;table.setText("Rapor hazırlanıyor...");updateButtons.run();
            new Thread(()->{
                String value=null,error=null;
                try{value=file==null?readScanReport():savedScanReportText(file);}catch(Exception e){error="Rapor okunamadı. Mevcut kayıtlar değiştirilmedi.";}
                final String report=value,message=error;
                runOnUiThread(()->{
                    if(isDestroyed()||isFinishing()||!dialog.isShowing())return;
                    busy[0]=false;shown[0]=report;chosen[0]=report==null?null:file;
                    header.setText(chosen[0]==null?"Güncel SQLite sonuçları":"Kayıtlı tarama raporu");
                    table.setText(message!=null?message:report==null?"Henüz tarama sonucu yok.":report);
                    scroll.scrollTo(0,0);updateButtons.run();
                });
            },"DilekciReportRead").start();
        };
        refresh.setOnClickListener(v->load.accept(null));
        aiAnalyze.setOnClickListener(v->{if(!busy[0]&&shown[0]!=null)showAiReportAnalysis(aggregateReportOnly(shown[0]));});
        save.setOnClickListener(v->{
            if(busy[0]||shown[0]==null||chosen[0]!=null)return;
            final String report=shown[0];busy[0]=true;updateButtons.run();
            new Thread(()->{
                File savedFile=null;try{savedFile=saveScanReport(report);}catch(Exception ignored){}
                final File created=savedFile;
                runOnUiThread(()->{
                    if(isDestroyed()||isFinishing()||!dialog.isShowing())return;
                    busy[0]=false;
                    if(created!=null){chosen[0]=created;header.setText("Kayıtlı tarama raporu");}
                    Toast.makeText(this,created!=null?"Rapor kaydedildi.":"Rapor kaydedilemedi.",Toast.LENGTH_SHORT).show();updateButtons.run();
                });
            },"DilekciReportSave").start();
        });
        history.setOnClickListener(v->{
            if(busy[0])return;
            File[] files=listSavedScanReports();
            if(files.length==0){Toast.makeText(this,"Kayıtlı rapor yok.",Toast.LENGTH_SHORT).show();return;}
            new android.app.AlertDialog.Builder(this).setTitle("KAYITLI TARAMA RAPORLARI").setItems(scanReportNames(files),(d,which)->load.accept(files[which])).setNegativeButton("İptal",null).show();
        });
        java.util.function.Consumer<List<File>> deleteReports=files->{
            if(busy[0]||files.isEmpty()||!dialog.isShowing())return;
            final List<File> targets=new ArrayList<>(files);
            final File displayed=chosen[0];
            android.app.AlertDialog confirm=new android.app.AlertDialog.Builder(this)
                .setTitle(targets.size()==1?"Rapor silinsin mi?":"Seçilen raporlar silinsin mi?")
                .setMessage(targets.size()+" kayıtlı rapor silinecek. Kanal listeleri, güncel SQLite sonuçları ve yarım kalan tarama korunur.")
                .setNegativeButton("İptal",null).setPositiveButton("Sil",(d,w)->{
                    if(busy[0]||!dialog.isShowing())return;
                    busy[0]=true;updateButtons.run();
                    new Thread(()->{
                        int removed=0;boolean displayedDeleted=false;
                        for(File file:targets){
                            try{
                                if(isSavedScanReport(file)&&file.delete()){
                                    removed++;if(file.equals(displayed))displayedDeleted=true;
                                }
                            }catch(Exception ignored){}
                        }
                        final int count=removed;final boolean reload=displayedDeleted;
                        runOnUiThread(()->{
                            if(isDestroyed()||isFinishing()||!dialog.isShowing())return;
                            busy[0]=false;
                            Toast.makeText(this,count+" rapor silindi | "+(targets.size()-count)+" silinemedi.",Toast.LENGTH_LONG).show();
                            if(reload)load.accept(null);else updateButtons.run();
                        });
                    },"DilekciReportDelete").start();
                }).create();
            confirm.show();
            Button cancel=confirm.getButton(android.app.AlertDialog.BUTTON_NEGATIVE);
            cancel.setFocusable(true);cancel.setFocusableInTouchMode(true);cancel.requestFocus();
        };
        removeOne.setOnClickListener(v->{if(!busy[0])showReportDeletePicker(false,chosen[0],deleteReports);});
        removeMany.setOnClickListener(v->{if(!busy[0])showReportDeletePicker(true,null,deleteReports);});
        send.setOnClickListener(v->{
            if(busy[0]||shown[0]==null)return;
            Intent share=new Intent(Intent.ACTION_SEND);share.setType("text/plain");
            share.putExtra(Intent.EXTRA_SUBJECT,"Dilekçi tarama sonuç raporu");share.putExtra(Intent.EXTRA_TEXT,aggregateReportOnly(shown[0]));
            try{startActivity(Intent.createChooser(share,"Raporu gönder"));}catch(Exception e){Toast.makeText(this,"Paylaşım uygulaması bulunamadı.",Toast.LENGTH_SHORT).show();}
        });
        research.setOnClickListener(v->{if(busy[0])return;dialog.dismiss();showResearchResults();});
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*.92f),(int)(getResources().getDisplayMetrics().heightPixels*.88f));
        Button close=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
        close.setFocusable(true);close.setFocusableInTouchMode(true);
        for(Button button:buttons){
            browserFocus(button,false);button.setTextColor(Color.WHITE);
            button.setOnFocusChangeListener((v,focused)->browserFocus(v,focused));
        }
        browserFocus(close,false);close.setTextColor(Color.WHITE);
        close.setOnFocusChangeListener((v,focused)->browserFocus(v,focused));
        Button[][] focusRows={{refresh,save,history,aiAnalyze},{removeOne,removeMany,send,research},{close}};
        for(int row=0;row<focusRows.length;row++)for(int col=0;col<focusRows[row].length;col++){
            final int rr=row,cc=col;
            focusRows[row][col].setOnKeyListener((v,key,event)->{
                if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;
                switch(key){
                    case android.view.KeyEvent.KEYCODE_DPAD_LEFT:
                    case android.view.KeyEvent.KEYCODE_DPAD_RIGHT:{
                        int step=key==android.view.KeyEvent.KEYCODE_DPAD_LEFT?-1:1;
                        for(int i=cc+step;i>=0&&i<focusRows[rr].length;i+=step)if(focusRows[rr][i].isEnabled()){focusRows[rr][i].requestFocus();return true;}
                        if(rr==2&&step<0){focusReportRow(focusRows[1],focusRows[1].length-1);return true;}
                        return true;
                    }
                    case android.view.KeyEvent.KEYCODE_DPAD_UP:
                        if(rr==0)scroll.requestFocus();else if(!focusReportRow(focusRows[rr-1],cc))scroll.requestFocus();
                        return true;
                    case android.view.KeyEvent.KEYCODE_DPAD_DOWN:
                        if(rr<2&&!focusReportRow(focusRows[rr+1],cc))close.requestFocus();return true;
                    default:return false;
                }
            });
        }
        scroll.setOnKeyListener((v,key,event)->{
            if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;
            if(key==android.view.KeyEvent.KEYCODE_DPAD_RIGHT||(key==android.view.KeyEvent.KEYCODE_DPAD_DOWN&&!scroll.canScrollVertically(1))){
                if(!focusReportRow(focusRows[0],0))close.requestFocus();return true;
            }
            return false;
        });
        updateButtons.run();load.accept(null);
        scroll.requestFocus();
    }

    private void showResearchResults(){
        ScrollView scroll=new ScrollView(this);
        scroll.setFocusable(true); scroll.setFocusableInTouchMode(true);
        TextView text=new TextView(this); text.setTextSize(14);
        text.setTextColor(Color.WHITE); text.setPadding(dp(16),dp(12),dp(16),dp(12));
        text.setText(lastResearchReport.replace(" | ","\n"));
        scroll.setBackgroundColor(Color.rgb(15,23,42));
        scroll.addView(text,new ScrollView.LayoutParams(-1,-2));
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this)
            .setTitle("ARAŞTIRMA SONUÇLARI").setView(scroll).setPositiveButton("Kapat",null).create();
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*.80f),(int)(getResources().getDisplayMetrics().heightPixels*.78f));
        Button close=dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
        close.setFocusable(true); close.setFocusableInTouchMode(true);
        close.setOnFocusChangeListener((v,focused)->{
            android.graphics.drawable.GradientDrawable bg=new android.graphics.drawable.GradientDrawable();
            bg.setColor(Color.rgb(30,41,59)); bg.setCornerRadius(dp(5));
            bg.setStroke(dp(3),focused?Color.YELLOW:Color.TRANSPARENT);
            close.setBackground(bg); close.setTextColor(Color.WHITE);
        });
        close.setOnKeyListener((v,key,event)->{
            if(event.getAction()==android.view.KeyEvent.ACTION_DOWN && key==android.view.KeyEvent.KEYCODE_DPAD_LEFT){scroll.requestFocus();return true;}
            return false;
        });
        scroll.setOnKeyListener((v,key,event)->{
            if(event.getAction()!=android.view.KeyEvent.ACTION_DOWN)return false;
            if(key==android.view.KeyEvent.KEYCODE_DPAD_RIGHT){close.requestFocus();return true;}
            if(key==android.view.KeyEvent.KEYCODE_DPAD_DOWN){scroll.smoothScrollBy(0,dp(72));return true;}
            if(key==android.view.KeyEvent.KEYCODE_DPAD_UP){scroll.smoothScrollBy(0,-dp(72));return true;}
            return false;
        });
        scroll.requestFocus();
    }
    private void publishResearchReport(String report){
        lastResearchReport=report; result.setText(report);
    }
    private void runDiscovery(String code,String scope,String title,Button country,Button download,String mode){
        country.setEnabled(false);download.setEnabled(false);
        result.setText(mode+" | "+title+" - yeni yayınlar araştırılıyor...");
        new Thread(()->{
            try{
                LinkedHashMap<String,String> output=discoverStreams(code);
                runOnUiThread(()->{
                    if(isDestroyed()||isFinishing())return;
                    try{
                        android.content.SharedPreferences prefs=getSharedPreferences("discovery_history_v9",MODE_PRIVATE);
                        Set<String> seen=new HashSet<>(prefs.getStringSet(scope,Collections.emptySet()));
                        for(Map<String,String> entries:saved.values())seen.addAll(entries.keySet());
                        int total=output.size();
                        output.keySet().removeAll(seen);
                        String report=mode+" | Bulunan: "+total+" | Eski: "+(total-output.size())+" | Yeni: "+output.size()+extraCatalogReport;
                        if(output.isEmpty()){publishResearchReport(report+"\nYeni kanal bulunamadı. Eski listeler korundu.");return;}
                        int before=saved.size();
                        if("*".equals(code)){
                            Map<String,LinkedHashMap<String,String>> grouped=new TreeMap<>();
                            for(Map.Entry<String,String> entry:output.entrySet()){
                                String name=entry.getValue();int split=name.indexOf(" | ");
                                String nation=split>0?name.substring(0,split):"Bilinmeyen ülke";
                                grouped.computeIfAbsent(nation,k->new LinkedHashMap<>()).put(entry.getKey(),split>0?name.substring(split+3):name);
                            }
                            Set<String> storedUrls=new HashSet<>();
                            for(Map.Entry<String,LinkedHashMap<String,String>> group:grouped.entrySet()){
                                int old=saved.size();addFolder(group.getKey(),group.getValue());
                                if(saved.size()>old)storedUrls.addAll(group.getValue().keySet());
                            }
                            output.keySet().retainAll(storedUrls);
                        }else addFolder(title,output);
                        if(saved.size()>before){
                            seen.addAll(output.keySet());
                            boolean stored=prefs.edit().putStringSet(scope,seen).commit();
                            publishResearchReport(report+" | Henüz test edilmedi."+(stored?"":" | Arama geçmişi kaydedilemedi."));
                        }else publishResearchReport(report+" | Yeni klasör kaydedilemedi.");
                    }finally{country.setEnabled(true);download.setEnabled(true);}
                });
            }catch(Exception e){runOnUiThread(()->{publishResearchReport("Arama tamamlanamadı. Katalog erişimini ve internet bağlantısını kontrol edin.");country.setEnabled(true);download.setEnabled(true);});}
        }).start();
    }

    private android.content.SharedPreferences extraCatalogPrefs(){
        return getSharedPreferences("approved_catalogs_v10",MODE_PRIVATE);
    }
    // Read-only inventory for comparing saved catalogue sources across devices.
    // No network requests, playback, credentials, or changes to existing records.
    private String extraCatalogInventory(){
        Set<String> sources=new HashSet<>(extraCatalogPrefs().getStringSet("urls",Collections.emptySet()));
        TreeMap<String,Integer> hosts=new TreeMap<>();
        int unknown=0;
        for(String source:sources){
            try{
                URL url=new URL(source);
                String host=url.getHost().toLowerCase(Locale.ROOT);
                if(!"https".equals(url.getProtocol())||host.isEmpty()||url.getUserInfo()!=null){unknown++;continue;}
                hosts.put(host,hosts.getOrDefault(host,0)+1);
            }catch(Exception e){unknown++;}
        }
        File dir=extraCatalogDirectory();
        File[] local=dir.listFiles((parent,name)->name.endsWith(".json"));
        StringBuilder info=new StringBuilder("Yerleşik katalog aileleri: 6 (World TV ile ortak; 2 sınırlı İspanya testi)")
            .append("\nKayıtlı HTTPS JSON katalogları: ").append(sources.size())
            .append("\nCihazdaki JSON katalog dosyaları: ");
        if(local!=null)info.append(local.length);
        else info.append(dir.exists()?"Okunamadı":"0");
        if(unknown>0)info.append("\nGeçersiz adres kaydı: ").append(unknown);
        int shown=0;
        for(Map.Entry<String,Integer> entry:hosts.entrySet()){
            if(shown++>=20){info.append("\nDiğer alan adları: ").append(hosts.size()-20);break;}
            info.append("\n • ").append(entry.getKey()).append(" (").append(entry.getValue()).append(")");
        }
        return info.append("\nSadece kayıt envanteri; yayın izni veya çalışması doğrulanmış değildir.").toString();
    }
    private void showExtraCatalogs(){
        EditText field=new EditText(this);
        field.setHint("https://.../catalog.json");
        field.setSingleLine(true);
        new android.app.AlertDialog.Builder(this).setTitle("İzinli ek katalog")
            .setMessage(extraCatalogInventory()+"\n\nYalnızca otomatik erişim ve yayın kullanım izni bulunan JSON kataloglarını ekleyin. Biçim: country, name, website, url, is_nsfw, authorized alanları olan JSON dizisi.")
            .setView(field).setNegativeButton("İptal",null)
            .setNeutralButton("Dosyadan yükle",(d,w)->showCatalogFileMenu())
            .setPositiveButton("Ekle",(d,w)->{
                try{
                    URL u=new URL(field.getText().toString().trim());
                    if(!"https".equals(u.getProtocol())||u.getUserInfo()!=null||u.getQuery()!=null||u.getRef()!=null||u.getHost().isEmpty())throw new IOException();
                    Set<String> sources=new HashSet<>(extraCatalogPrefs().getStringSet("urls",Collections.emptySet()));
                    sources.add(u.toExternalForm());
                    if(!extraCatalogPrefs().edit().putStringSet("urls",sources).commit())throw new IOException();
                    result.setText("İzinli katalog kaydedildi. Sonraki aramada kullanılacak.");
                }catch(Exception e){result.setText("Katalog kaydedilemedi. HTTPS adresini kontrol edin.");}
            }).show();
    }
    // Separate, metadata-only comparison. Never enters the source or channel stores.
    private android.content.SharedPreferences worldCatalogInventoryPrefs(){
        return getSharedPreferences("worldtv_inventory_report_v1",MODE_PRIVATE);
    }
    // Research-only publisher directory; never promotes an entry to a media source.
    private boolean readingPublisherDirectory=false;
    private android.content.SharedPreferences publisherDirectoryPrefs(){
        return getSharedPreferences("publisher_directory_reference_v1",MODE_PRIVATE);
    }
    private void showPublisherDirectory(){
        if(isFinishing()||isDestroyed())return;
        String saved=publisherDirectoryPrefs().getString("report","");
        new android.app.AlertDialog.Builder(this).setTitle("Ortak yayıncı kaynak dizini")
            .setMessage(saved==null||saved.isEmpty()?"Henüz kaynak dizini yüklenmedi. Dilekci_Ortak_Yayin_Kaynaklari.json dosyasını seçin. Bu rehber yayıncı bilgilerini gösterir; M3U listesi değildir ve tarama başlatmaz.":saved)
            .setNeutralButton("JSON dosyası seç",(d,w)->{
                if(readingPublisherDirectory)return;
                try{
                    Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);pick.setType("*/*");
                    startActivityForResult(pick,67);
                }catch(Exception e){Toast.makeText(this,"Dosya seçici açılamadı.",Toast.LENGTH_SHORT).show();}
            }).setPositiveButton("Kapat",null).show();
    }
    private static String publisherDirectoryField(JSONObject entry,String key,int max) throws Exception{
        Object value=entry.opt(key);
        if(!(value instanceof String))throw new IOException("Eksik alan");
        String s=((String)value).trim();
        if(s.isEmpty()||s.length()>max)throw new IOException("Alan sınırı");
        for(int i=0;i<s.length();i++)if(Character.isISOControl(s.charAt(i)))throw new IOException("Geçersiz alan");
        return s;
    }
    private static void appendPublisherDirectoryGroup(StringBuilder report,JSONArray items,String kind,String title) throws Exception{
        report.append("\n").append(title).append("\n");
        for(int i=0;i<items.length();i++){
            JSONObject item=items.getJSONObject(i);
            if(!kind.equals(item.getString("type"))||!item.has("stream_url")||!item.isNull("stream_url")||!Boolean.FALSE.equals(item.opt("m3u_importable")))throw new IOException("Dizin türü");
            String name=publisherDirectoryField(item,"name",100);
            String region=publisherDirectoryField(item,"region",100);
            String website=publisherDirectoryField(item,"website",512);
            java.net.URI url=new java.net.URI(website);
            if(!"https".equalsIgnoreCase(url.getScheme())||url.getHost()==null||url.getHost().isEmpty()||url.getUserInfo()!=null)throw new IOException("Web adresi");
            report.append("• ").append(name).append(" — ").append(region).append("\n").append(website).append("\n");
        }
    }
    private static String summarizePublisherDirectory(String raw) throws Exception{
        JSONObject root=new JSONObject(raw.replaceFirst("^\\uFEFF",""));
        if(root.getInt("version")!=1||root.getInt("verified_direct_m3u_count")!=0)throw new IOException("Dizin sürümü");
        JSONArray directories=root.getJSONArray("directories"),pages=root.getJSONArray("publisher_live_pages");
        int count=directories.length()+pages.length();
        if(count<1||count>200)throw new IOException("Dizin boyutu");
        StringBuilder report=new StringBuilder("Kurum dizinleri: ").append(directories.length())
            .append("\nYayıncı sayfaları: ").append(pages.length()).append("\nM3U'ya eklenen kanal: 0\n");
        appendPublisherDirectoryGroup(report,directories,"publisher_directory","KURUM DİZİNLERİ");
        appendPublisherDirectoryGroup(report,pages,"publisher_live_page","YAYINCI SAYFALARI");
        return report.append("\nYalnızca başvuru bilgileri. Sayfalar açılmaz; kanal listesine, AI aramasına ve taramaya aktarılmaz.").toString();
    }
    private void readPublisherDirectory(Uri uri){
        if(readingPublisherDirectory)return;
        readingPublisherDirectory=true;
        new Thread(()->{
            boolean ok=false;
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("Dosya okunamadı");
                String summary=summarizePublisherDirectory(new String(bounded(in,128*1024),StandardCharsets.UTF_8));
                ok=publisherDirectoryPrefs().edit().putString("report",summary).commit();
            }catch(Exception ignored){}
            final boolean saved=ok;
            runOnUiThread(()->{
                readingPublisherDirectory=false;
                if(isFinishing()||isDestroyed())return;
                Toast.makeText(this,saved?"Kaynak dizini kaydedildi":"Geçersiz veya okunamayan kaynak dizini. Kanal kayıtları değişmedi.",Toast.LENGTH_SHORT).show();
                showPublisherDirectory();
            });
        }).start();
    }
    // Explicit, opt-in publisher catalog batch. This does not crawl websites,
    // download video, alter the original discovery, or start a quality test.
    private static final int BULK_JSON_PICK=68;
    private static final String BULK_WORLD_PREFIX="Dünya toplu • ";
    private static final long BULK_BYTES_LIMIT=64L*1024*1024;
    private static final Set<String> BULK_COUNTRIES=Collections.unmodifiableSet(new HashSet<>(Arrays.asList(Locale.getISOCountries())));
    private static final Set<String> BULK_AGE=Collections.unmodifiableSet(new HashSet<>(Arrays.asList("all","general","family","g","tv-g","u")));
    private static final java.util.regex.Pattern BULK_BLOCKED=java.util.regex.Pattern.compile(
        "(^|[^a-z0-9])(adult|xxx|porn|nsfw|18plus|18\\+|casino|gambling|betting|bahis|erotik|tobacco|vape|alcohol)([^a-z0-9]|$)");
    private static final class BulkCatalogRow {
        final String url,country,metadata;
        BulkCatalogRow(String url,String country,String metadata){this.url=url;this.country=country;this.metadata=metadata;}
    }
    private static final class BulkCatalogBatch {
        final LinkedHashMap<String,BulkCatalogRow> rows=new LinkedHashMap<>();
        final ArrayList<String> notes=new ArrayList<>();
        long read,excluded,duplicates,existing,bytes;
        int completed,failed,stored,countries;
        boolean canceled,limit,saveFailed;
        final ArrayList<String> folderIds=new ArrayList<>();
    }
    private static final class BulkCatalogLimit extends IOException {
        BulkCatalogLimit(){super("Toplu katalog sınırı");}
    }
    private android.content.SharedPreferences bulkCatalogPrefs(){
        return getSharedPreferences("world_bulk_catalog_v1",MODE_PRIVATE);
    }
    private static String bulkCategory(String value){
        String s=Normalizer.normalize(value.trim().toLowerCase(Locale.ROOT),Normalizer.Form.NFD)
            .replaceAll("\\p{M}","").replace('ı','i');
        switch(s){
            case "education":case "egitim":return "Eğitim";
            case "documentary":case "documentaries":case "belgesel":return "Belgesel";
            case "kids":case "children":case "cocuk":return "Çocuk";
            case "weather":case "hava durumu":return "Hava durumu";
            case "culture":case "kultur":return "Kültür";
            case "science":case "bilim":return "Bilim";
            case "public service":case "kamu":return "Kamu hizmeti";
            case "news":case "haber":return "Haber";
            default:return null;
        }
    }
    // Reject credentials, tokens, local/numeric hosts, non-HTTPS, redirects
    // (at download time) and ambiguous URL encodings outside normal URI paths.
    private static java.net.URI bulkHttps(String value){
        if(value==null||value.length()>2048||!value.equals(value.trim()))return null;
        try{
            java.net.URI u=new java.net.URI(value);
            String host=u.getHost();
            if(!"https".equalsIgnoreCase(u.getScheme())||host==null||u.getUserInfo()!=null||
                u.getRawQuery()!=null||u.getRawFragment()!=null||(u.getPort()!=-1&&u.getPort()!=443))return null;
            host=host.toLowerCase(Locale.ROOT);
            if(!host.matches("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)+")||
                !host.substring(host.lastIndexOf('.')+1).matches("[a-z][a-z0-9-]*")||
                host.endsWith(".local")||host.endsWith(".localhost")||host.endsWith(".internal")||
                host.endsWith(".lan")||host.endsWith(".home")||host.endsWith(".test")||
                host.endsWith(".invalid")||host.endsWith(".onion"))return null;
            return u;
        }catch(Exception e){return null;}
    }
    private static boolean bulkSamePublisher(String domain,String host){
        String root=domain.toLowerCase(Locale.ROOT).replaceFirst("^www[.]","");
        String child=host.toLowerCase(Locale.ROOT);
        return child.equals(root)||child.endsWith("."+root);
    }
    private static BulkCatalogRow bulkValidateRow(JSONObject row,String publisherHost){
        if(row==null||!Boolean.FALSE.equals(row.opt("is_nsfw"))||!Boolean.TRUE.equals(row.opt("authorized")))return null;
        if(!(row.opt("country") instanceof String)||!(row.opt("name") instanceof String)||
            !(row.opt("category") instanceof String)||!(row.opt("age_rating") instanceof String)||
            !(row.opt("website") instanceof String)||!(row.opt("url") instanceof String))return null;
        String country=row.optString("country").trim().toUpperCase(Locale.ROOT),name=row.optString("name").trim();
        String category=bulkCategory(row.optString("category")),age=row.optString("age_rating").trim().toLowerCase(Locale.ROOT);
        if(!BULK_COUNTRIES.contains(country)||name.isEmpty()||name.length()>160||
            name.matches("(?s).*\\p{Cntrl}.*")||category==null||!BULK_AGE.contains(age)||
            BULK_BLOCKED.matcher(name.toLowerCase(Locale.ROOT)).find())return null;
        java.net.URI website=bulkHttps(row.optString("website")),stream=bulkHttps(row.optString("url"));
        if(website==null||stream==null||!bulkSamePublisher(website.getHost(),stream.getHost())||
            (publisherHost!=null&&!bulkSamePublisher(website.getHost(),publisherHost))||
            stream.getPath()==null||!stream.getPath().toLowerCase(Locale.ROOT).endsWith(".m3u8")||
            BULK_BLOCKED.matcher((stream.getHost()+"/"+stream.getPath()).toLowerCase(Locale.ROOT)).find())return null;
        try{
            String url=stream.normalize().toASCIIString();
            String metadata=M3U_META+new JSONObject().put("name",name).put("country",country).put("category",category).toString();
            return new BulkCatalogRow(url,country,metadata);
        }catch(Exception e){return null;}
    }
    private static boolean bulkPublicAddress(java.net.InetAddress ip){
        if(ip.isAnyLocalAddress()||ip.isLoopbackAddress()||ip.isLinkLocalAddress()||ip.isSiteLocalAddress()||ip.isMulticastAddress())return false;
        byte[] bytes=ip.getAddress();
        if(bytes.length==4){
            int a=bytes[0]&255,b=bytes[1]&255;
            return a!=0&&a!=10&&a!=127&&a<224&&!(a==100&&b>=64&&b<=127)&&
                !(a==169&&b==254)&&!(a==172&&b>=16&&b<=31)&&!(a==192&&b==168)&&
                !(a==198&&(b==18||b==19));
        }
        return bytes.length==16&&(bytes[0]&224)==32; // global IPv6 only
    }
    private byte[] bulkDownloadJson(String source,java.util.concurrent.atomic.AtomicReference<okhttp3.Call> current,
                                    java.util.concurrent.atomic.AtomicBoolean stop,int limit)throws Exception{
        java.net.URI uri=bulkHttps(source);
        if(uri==null||uri.getPath()==null||!uri.getPath().toLowerCase(Locale.ROOT).endsWith(".json"))throw new IOException();
        okhttp3.OkHttpClient client=new okhttp3.OkHttpClient.Builder()
            .dns(host->{
                List<java.net.InetAddress> addresses=okhttp3.Dns.SYSTEM.lookup(host);
                for(java.net.InetAddress address:addresses)if(!bulkPublicAddress(address))throw new java.net.UnknownHostException("Genel adres gerekli");
                return addresses;
            }).proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(8,java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(12,java.util.concurrent.TimeUnit.SECONDS).callTimeout(25,java.util.concurrent.TimeUnit.SECONDS)
            .connectionPool(new okhttp3.ConnectionPool(0,1,java.util.concurrent.TimeUnit.SECONDS)).build();
        okhttp3.Call call=client.newCall(new okhttp3.Request.Builder().url(uri.toASCIIString()).header("Accept","application/json").build());
        current.set(call);
        try{
            if(stop.get())throw new IOException("İptal");
            try(okhttp3.Response response=call.execute()){
                if(response.code()!=200||response.body()==null)throw new IOException();
                if(response.body().contentLength()>limit)throw new IOException();
                try(InputStream in=response.body().byteStream()){return bounded(in,limit);}
            }
        }finally{current.compareAndSet(call,null);client.connectionPool().evictAll();}
    }
    private void bulkParseRows(byte[] bytes,String host,BulkCatalogBatch batch,
                               java.util.concurrent.atomic.AtomicBoolean stop)throws Exception{
        JSONArray array=new JSONArray(new String(bytes,StandardCharsets.UTF_8).replaceFirst("^\\uFEFF",""));
        for(int i=0;i<array.length();i++){
            if(stop.get()||isDestroyed()||isFinishing())throw new IOException("İptal");
            batch.read++;
            BulkCatalogRow row=bulkValidateRow(array.optJSONObject(i),host);
            if(row==null){batch.excluded++;continue;}
            if(batch.rows.containsKey(row.url)){batch.duplicates++;continue;}
            if(batch.rows.size()>=MAX_SCAN_CHANNELS)throw new BulkCatalogLimit();
            batch.rows.put(row.url,row);
        }
    }
    // One atomic folder transaction for every country; no legacy folder is rewritten
    // from a stale in-memory snapshot. Scan output uses the existing merge mode.
    private void bulkCommit(BulkCatalogBatch batch,java.util.concurrent.atomic.AtomicBoolean stop)throws IOException{
        synchronized(FOLDER_STORAGE_LOCK){
            if(stop.get()||isDestroyed()||isFinishing()){batch.canceled=true;return;}
            if(ScanService.running){batch.saveFailed=true;return;}
            LinkedHashMap<String,LinkedHashMap<String,String>> latest=readFolderStorage(this);
            for(Map<String,String> old:latest.values())for(String url:old.keySet()){
                if(batch.rows.remove(url)!=null)batch.existing++;
            }
            if(batch.rows.isEmpty())return;
            TreeMap<String,LinkedHashMap<String,String>> byCountry=new TreeMap<>();
            for(BulkCatalogRow row:batch.rows.values())
                byCountry.computeIfAbsent(row.country,k->new LinkedHashMap<>()).put(row.url,row.metadata);
            String stamp=new java.text.SimpleDateFormat("dd.MM HH:mm:ss",Locale.ROOT).format(new Date());
            ArrayList<String> ids=new ArrayList<>();
            for(Map.Entry<String,LinkedHashMap<String,String>> entry:byCountry.entrySet()){
                String country=new Locale("",entry.getKey()).getDisplayCountry(new Locale("tr","TR"));
                String id=BULK_WORLD_PREFIX+country+" - "+stamp+" - "+UUID.randomUUID().toString().substring(0,8);
                latest.put(id,entry.getValue());ids.add(id);
            }
            if(stop.get()||isDestroyed()||isFinishing()){batch.canceled=true;return;}
            if(ScanService.running){batch.saveFailed=true;return;}
            if(!writeFolderStorage(this,latest)){batch.saveFailed=true;return;}
            folderRevision++;
            batch.folderIds.addAll(ids);batch.stored=batch.rows.size();batch.countries=ids.size();
        }
    }
    private String bulkReport(BulkCatalogBatch batch,int count){
        String state=batch.canceled?"İptal edildi; yeni liste kaydedilmedi":batch.limit?"Sınır aşıldı; yeni liste kaydedilmedi":
            batch.saveFailed?"Kayıt tamamlanamadı; eski listeler korundu":batch.stored>0?"Yeni listeler kaydedildi":"Yeni uygun kayıt yok";
        StringBuilder text=new StringBuilder("DÜNYA GENELİ TOPLU KATALOG RAPORU\n")
            .append(new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm:ss",Locale.ROOT).format(new Date()))
            .append("\nDurum: ").append(state)
            .append("\n\nSeçilen JSON: ").append(count).append("\nOkunan katalog: ").append(batch.completed)
            .append("\nOkunamayan: ").append(batch.failed).append("\nİşlenen satır: ").append(batch.read)
            .append("\nİzin/yaş/biçim filtresi reddi: ").append(batch.excluded)
            .append("\nAynı yayın adresi: ").append(batch.duplicates).append("\nÖnceki kayıtlarda bulunan: ").append(batch.existing)
            .append("\nYeni kaydedilen aday: ").append(batch.stored).append("\nÜlke klasörü: ").append(batch.countries)
            .append("\n\n720p / 60 saniye kalite testi henüz yapılmadı. Kaynak izin ve yaş bilgisi katalog beyanıdır; kesin doğrulama değildir.");
        if(!batch.notes.isEmpty()){text.append("\n\nKaynak özeti:");for(String note:batch.notes)text.append("\n").append(note);}
        if(batch.completed+batch.failed>batch.notes.size())text.append("\nDiğer kaynaklar toplam sayıya dahildir.");
        return text.toString();
    }
    private void showBulkReport(String report){
        ScrollView scroll=new ScrollView(this);
        TextView text=new TextView(this);text.setPadding(dp(16),dp(12),dp(16),dp(12));text.setTextSize(14);text.setTextColor(Color.WHITE);text.setText(report);
        scroll.setFocusable(true);scroll.setFocusableInTouchMode(true);
        scroll.addView(text);scroll.setBackgroundColor(Color.rgb(15,23,42));
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("Toplu katalog sonucu")
            .setView(scroll).setNegativeButton("Kapat",null)
            .setPositiveButton("Özet gönder",(d,w)->{
                Intent share=new Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT,"Dilekçi toplu katalog raporu").putExtra(Intent.EXTRA_TEXT,report);
                try{startActivity(Intent.createChooser(share,"Özeti gönder"));}catch(Exception e){Toast.makeText(this,"Paylaşım açılamadı.",Toast.LENGTH_SHORT).show();}
            }).create();
        dialog.show();
        if(dialog.getWindow()!=null)dialog.getWindow().setLayout((int)(getResources().getDisplayMetrics().widthPixels*.90f),(int)(getResources().getDisplayMetrics().heightPixels*.88f));
        scroll.requestFocus();
    }
    private boolean bulkReady(){
        if(!storageOK||preparingScan||importingExtraCatalog||ScanService.running){
            Toast.makeText(this,"Önce mevcut işlem veya tarama tamamlansın; kayıtlar korunuyor.",Toast.LENGTH_LONG).show();return false;
        }
        return true;
    }
    private void startBulkCatalog(List<Uri> files,List<String> sources){
        if(!bulkReady())return;
        final int count=files.size()+sources.size();if(count==0)return;
        preparingScan=true;
        final java.util.concurrent.atomic.AtomicBoolean stop=new java.util.concurrent.atomic.AtomicBoolean(false);
        final java.util.concurrent.atomic.AtomicReference<okhttp3.Call> current=new java.util.concurrent.atomic.AtomicReference<>();
        final android.app.AlertDialog progress=new android.app.AlertDialog.Builder(this).setTitle("Dünya geneli toplu katalog")
            .setMessage("JSON kayıtları hazırlanıyor...").setCancelable(false).setNegativeButton("Durdur",null).create();
        progress.show();
        Button cancel=progress.getButton(android.app.AlertDialog.BUTTON_NEGATIVE);
        cancel.setOnClickListener(v->{stop.set(true);okhttp3.Call call=current.get();if(call!=null)call.cancel();cancel.setEnabled(false);progress.setMessage("İptal ediliyor...");});
        new Thread(()->{
            BulkCatalogBatch batch=new BulkCatalogBatch();
            for(int i=0;i<count;i++){
                if(stop.get()||isDestroyed()||isFinishing()){batch.canceled=true;break;}
                int number=i+1; boolean local=i<files.size();
                String label=(local?"Dosya ":"Katalog ")+number;
                runOnUiThread(()->{if(!isDestroyed()&&progress.isShowing()&&!stop.get())progress.setMessage("JSON "+number+"/"+count+" işleniyor...");});
                long before=batch.read,oldExcluded=batch.excluded,oldDuplicates=batch.duplicates;int oldSize=batch.rows.size();
                try{
                    long remaining=BULK_BYTES_LIMIT-batch.bytes;
                    if(remaining<=0)throw new BulkCatalogLimit();
                    int limit=(int)Math.min(EXTRA_CATALOG_LIMIT,remaining);
                    byte[] bytes;String host=null;
                    if(local){
                        try(InputStream in=getContentResolver().openInputStream(files.get(i))){
                            if(in==null)throw new IOException();bytes=bounded(in,limit);
                        }
                    }else{
                        String source=sources.get(i-files.size());java.net.URI uri=bulkHttps(source);
                        if(uri==null)throw new IOException();host=uri.getHost();
                        bytes=bulkDownloadJson(source,current,stop,limit);
                    }
                    batch.bytes+=bytes.length;
                    bulkParseRows(bytes,host,batch,stop);
                    batch.completed++;
                    if(batch.notes.size()<30)batch.notes.add(label+": "+(batch.read-before)+" satır; "+(batch.rows.size()-oldSize)+" aday; "+(batch.excluded-oldExcluded)+" elenen; "+(batch.duplicates-oldDuplicates)+" tekrar");
                }catch(BulkCatalogLimit e){batch.limit=true;break;}
                catch(Exception e){
                    if(stop.get()||isDestroyed()||isFinishing()){batch.canceled=true;break;}
                    batch.failed++;
                    if(batch.notes.size()<30)batch.notes.add(label+": okunamadı (erişim, boyut veya biçim)");
                }
            }
            if(stop.get()||isDestroyed()||isFinishing())batch.canceled=true;
            if(!batch.canceled&&!batch.limit&&!batch.rows.isEmpty()){
                runOnUiThread(()->{if(!isDestroyed()&&progress.isShowing()){cancel.setEnabled(false);progress.setMessage("Ülke klasörleri güvenli olarak kaydediliyor...");}});
                try{bulkCommit(batch,stop);}catch(Exception e){batch.saveFailed=true;}
            }
            String report=bulkReport(batch,count);
            boolean savedReport=bulkCatalogPrefs().edit().putString("last_report",report).commit();
            final String shown=report+(savedReport?"":"\nÖzet rapor kalıcı olarak kaydedilemedi.");
            runOnUiThread(()->{
                preparingScan=false;
                if(isDestroyed()||isFinishing())return;
                if(progress.isShowing())progress.dismiss();
                if(!batch.folderIds.isEmpty()){
                    if(refreshWorldTvFoldersFromDisk()){
                        selected.clear();selected.addAll(batch.folderIds);selected.retainAll(saved.keySet());renderFolders();
                    }
                }
                publishResearchReport(shown);showBulkReport(shown);
            });
        },"DilekciBulkPublisherCatalog").start();
    }
    private void confirmBulkCatalog(List<Uri> files,List<String> sources){
        if(files.isEmpty()&&sources.isEmpty())return;
        new android.app.AlertDialog.Builder(this).setTitle("Katalog kullanım onayı")
            .setMessage((files.size()+sources.size())+" JSON seçildi. Sadece yayıncının izin verdiği, tüm yaşlara uygun, açık katalogları kullanın.\n\nBu işlem JSON kayıtlarını kontrol eder; video indirmez, otomatik tarama başlatmaz. 50.000 benzersiz aday sınırı ve önceki kayıtlar korunur.")
            .setNegativeButton("İptal",null).setPositiveButton("İşle",(d,w)->startBulkCatalog(new ArrayList<>(files),new ArrayList<>(sources))).show();
    }
    private void pickBulkSources(){
        if(!bulkReady())return;
        ArrayList<String> urls=new ArrayList<>();
        for(String source:extraCatalogPrefs().getStringSet("urls",Collections.emptySet())){
            java.net.URI u=bulkHttps(source);
            if(u!=null&&u.getPath()!=null&&u.getPath().toLowerCase(Locale.ROOT).endsWith(".json"))urls.add(source);
        }
        Collections.sort(urls);
        if(urls.isEmpty()){new android.app.AlertDialog.Builder(this).setTitle("Kayıtlı yayıncı katalogları")
            .setMessage("Uygun kayıtlı HTTPS JSON adresi yok. İzinli Ek Katalog bölümünden yayıncının kendi izinli JSON kataloğunu ekleyebilir veya çoklu dosya yükleyebilirsiniz.")
            .setPositiveButton("Kapat",null).show();return;}
        CharSequence[] labels=new CharSequence[urls.size()];boolean[] chosen=new boolean[urls.size()];
        for(int i=0;i<urls.size();i++){java.net.URI u=bulkHttps(urls.get(i));String label=u.getHost()+u.getPath();labels[i]=label.length()>110?label.substring(0,110)+"…":label;}
        android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this).setTitle("Onaylı yayıncı JSON kataloglarını seç")
            .setMultiChoiceItems(labels,chosen,(d,i,checked)->chosen[i]=checked)
            .setNegativeButton("İptal",null).setNeutralButton("Tümünü seç",null).setPositiveButton("İndir ve kontrol et",(d,w)->{
                ArrayList<String> selectedUrls=new ArrayList<>();
                for(int i=0;i<chosen.length;i++)if(chosen[i])selectedUrls.add(urls.get(i));
                confirmBulkCatalog(Collections.emptyList(),selectedUrls);
            }).create();
        dialog.show();
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->{
            boolean all=true;for(boolean checked:chosen)if(!checked){all=false;break;}
            for(int i=0;i<chosen.length;i++){chosen[i]=!all;dialog.getListView().setItemChecked(i,!all);}
            ((Button)v).setText(all?"Tümünü seç":"Seçimi kaldır");
        });
    }
    private void showBulkCatalogMenu(){
        if(!bulkReady())return;
        new android.app.AlertDialog.Builder(this).setTitle("Dünya geneli toplu katalog")
            .setItems(new String[]{"JSON dosyalarını toplu yükle","Kayıtlı yayıncı kataloglarını seç ve indir","Son toplu katalog raporu","JSON biçimi ve filtre kuralları"},(d,i)->{
                if(i==0){
                    try{Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);startActivityForResult(pick,BULK_JSON_PICK);}
                    catch(Exception e){Toast.makeText(this,"Dosya seçici açılamadı.",Toast.LENGTH_SHORT).show();}
                }else if(i==1)pickBulkSources();
                else if(i==2){String report=bulkCatalogPrefs().getString("last_report","");showBulkReport(report.isEmpty()?"Henüz toplu katalog raporu yok.":report);}
                else new android.app.AlertDialog.Builder(this).setTitle("Toplu JSON kuralları")
                    .setMessage("JSON dizisi: country, name, website, url, authorized, is_nsfw, category, age_rating.\n\nYayıncının doğrulanmış açık izinli HTTPS HLS adresleri; authorized=true, is_nsfw=false; tüm yaşlara uygunluk (all/G/TV-G/family/general/U) ve desteklenen kategori (eğitim, belgesel, çocuk, kültür, bilim, hava durumu, kamu veya haber) gerekir. Eksik veya belirsiz kayıtlar bu yeni moda alınmaz. Eski JSON sistemi korunur.\n\nDosya başına 8 MB, toplam 64 MB; en fazla 50.000 benzersiz aday. Ülke ve kategori bilgileri mevcut kayıt biçiminde korunur.")
                    .setPositiveButton("Kapat",null).show();
            }).setNegativeButton("Geri",(d,w)->showCatalogFileMenu()).show();
    }

    // Unified local JSON inbox. Reports are separate from all channel/list storage.
    // Repository documents are counted only; no addresses, code or plugins are stored,
    // invoked, opened or forwarded. Only the existing strict publisher path can import media.
    private static final int JSON_INBOX_PICK=69,JSON_INBOX_CAP=100,JSON_INBOX_FILES=20;
    private boolean readingJsonInbox=false;
    private android.content.SharedPreferences jsonInboxPrefs(){
        return getSharedPreferences("json_inbox_reports_v1",MODE_PRIVATE);
    }
    private static final class JsonInboxInfo {
        final String kind,report;
        final boolean publisherCandidate;
        JsonInboxInfo(String kind,String report,boolean publisherCandidate){
            this.kind=kind;this.report=report;this.publisherCandidate=publisherCandidate;
        }
    }
    private static String jsonInboxRepoReport(JSONObject root)throws Exception{
        if(!Integer.valueOf(1).equals(root.opt("version")))throw new IOException("Sürüm");
        JSONArray rows=root.getJSONArray("repos");
        if(rows.length()<1||rows.length()>250)throw new IOException("Sayı");
        int plugins=0,addons=0,repos=0,duplicates=0;
        HashSet<String> names=new HashSet<>();
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.getJSONObject(i);
            Object name=row.opt("name");
            if(!(name instanceof String)||((String)name).trim().isEmpty()||((String)name).length()>160)throw new IOException("Ad");
            String platform=row.optString("platform");
            if(!platform.equals(row.optString("type")))throw new IOException("Tür");
            if("cloudstream".equals(platform))repos++;
            else if("nuvio".equals(platform)&&"plugin".equals(row.optString("nuvioKind")))plugins++;
            else if("nuvio".equals(platform)&&"addon".equals(row.optString("nuvioKind")))addons++;
            else throw new IOException("Tür");
            if(!names.add(((String)name).trim().toLowerCase(Locale.ROOT).replaceAll("\\s+"," ")))duplicates++;
        }
        return "Toplam inceleme kaydı: "+rows.length()+"\nNuvio Plugin: "+plugins+"\nNuvio Addon: "+addons
            +"\nCloudStream depo: "+repos+"\nTekrarlanan ad: "+duplicates
            +"\n\nYalnızca sayısal inceleme. Yayın izni ve içerik doğrulanmadı. Adresler ve kod alınmadı; eklenti etkinleştirilmedi.";
    }
    private JsonInboxInfo classifyJsonInbox(String raw)throws Exception{
        raw=raw.replaceFirst("^\\uFEFF","").trim();
        if(raw.startsWith("{")){
            JSONObject root=new JSONObject(raw);
            String schema=root.optString("schema");
            if("dilekci.catalog.review_inventory.v1".equals(schema))
                return new JsonInboxInfo("İnceleme envanteri",summarizeReviewInventory(raw),false);
            if("dilekci.review.summary.v1".equals(schema)){
                validateSharedReviewSummary(root);
                return new JsonInboxInfo("Ortak inceleme özeti","Toplam inceleme kaydı: "+root.getInt("total")
                    +"\nNuvio Plugin: "+root.getInt("plugins")+"\nNuvio Addon: "+root.getInt("addons")
                    +"\nCloudStream depo: "+root.getInt("repositories")+"\nTekrarlanan ad: "+root.getInt("duplicates")
                    +"\n\nYalnızca sayısal özet. Yayın izni ve içerik doğrulanmadı.",false);
            }
            if(root.has("directories")&&root.has("publisher_live_pages")){
                summarizePublisherDirectory(raw); // validates structure; directory URLs are not archived here
                JSONArray directories=root.getJSONArray("directories"),pages=root.getJSONArray("publisher_live_pages");
                StringBuilder report=new StringBuilder("Kurum dizinleri: ").append(directories.length())
                    .append("\nYayıncı sayfaları: ").append(pages.length()).append("\nM3U'ya alınan kanal: 0");
                int shown=0;
                for(JSONArray group:Arrays.asList(directories,pages))for(int i=0;i<group.length()&&shown<15;i++){
                    JSONObject row=group.getJSONObject(i);
                    String name=row.getString("name"),region=row.getString("region");
                    if(name.contains("://")||region.contains("://"))continue;
                    report.append("\n• ").append(name).append(" — ").append(region);shown++;
                }
                if(directories.length()+pages.length()>shown)report.append("\nDiğer kayıt: ").append(directories.length()+pages.length()-shown);
                report.append("\n\nYalnızca başvuru raporu. Yayın adresleri arşivlenmedi; taramaya aktarılmadı.");
                return new JsonInboxInfo("Yayıncı başvuru dizini",report.toString(),false);
            }
            if(root.has("repos")&&!root.has("schema"))
                return new JsonInboxInfo("Depo / eklenti incelemesi",jsonInboxRepoReport(root),false);
            throw new IOException("Desteklenmeyen JSON türü");
        }
        if(raw.startsWith("[")){
            JSONArray rows=new JSONArray(raw);
            if(rows.length()<1||rows.length()>MAX_SCAN_CHANNELS)throw new IOException("Katalog sınırı");
            int allowed=0,rejected=0,duplicates=0;
            boolean hasPublisherFields=false;
            HashSet<String> urls=new HashSet<>();
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.optJSONObject(i);
                if(row!=null&&row.has("country")&&row.has("name")&&row.has("website")&&row.has("url"))hasPublisherFields=true;
                BulkCatalogRow candidate=bulkValidateRow(row,null);
                if(candidate==null)rejected++;
                else if(!urls.add(candidate.url))duplicates++;
                else allowed++;
            }
            if(!hasPublisherFields)throw new IOException("Desteklenmeyen dizi");
            return new JsonInboxInfo("Yayıncı kataloğu ön kontrolü","Toplam satır: "+rows.length()
                +"\nBiçim ve beyan filtresini geçen: "+allowed+"\nElenen: "+rejected+"\nTekrarlanan: "+duplicates
                +"\n\nBu ön rapor kanal kaydetmez. İzin ve içerik uygunluğu yayıncıdan doğrulanmalıdır. "
                +"Yalnızca ek onayla mevcut sıkı katalog işleme adımına geçilebilir.",allowed>0);
        }
        throw new IOException("JSON biçimi");
    }
    private static String jsonInboxHash(byte[] contents)throws Exception{
        byte[] bytes=java.security.MessageDigest.getInstance("SHA-256").digest(contents);
        StringBuilder out=new StringBuilder(64);
        for(byte b:bytes){int n=b&255;out.append(Character.forDigit(n>>>4,16)).append(Character.forDigit(n&15,16));}
        return out.toString();
    }
    private String jsonInboxLabel(Uri uri,int index){
        String name="JSON dosyası "+index;
        try(android.database.Cursor cursor=getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME},null,null,null)){
            if(cursor!=null&&cursor.moveToFirst()&&cursor.getString(0)!=null){
                String raw=cursor.getString(0).trim();
                // A document name is only a label, never interpreted as a path or link.
                if(!raw.isEmpty()&&!raw.contains("://")&&!raw.contains("/")&&!raw.contains("\\")){
                    raw=raw.replaceAll("[\\p{Cntrl}\\p{Cf}]"," ");
                    name=raw.length()>96?raw.substring(0,96):raw;
                }
            }
        }catch(Exception ignored){}
        return name;
    }
    private JSONArray jsonInboxReadArchive()throws Exception{
        JSONArray rows=new JSONArray(jsonInboxPrefs().getString("reports","[]"));
        if(rows.length()>JSON_INBOX_CAP)throw new IOException("Arşiv sınırı");
        HashSet<String> ids=new HashSet<>();
        for(int i=0;i<rows.length();i++){
            JSONObject item=rows.getJSONObject(i);
            String id=item.getString("id");
            if(!id.matches("[0-9a-f]{64}")||!ids.add(id)||item.getString("label").length()>96
                ||item.getString("kind").length()>80||item.getString("report").length()>4096
                ||item.getString("date").length()>40)throw new IOException("Arşiv biçimi");
        }
        return rows;
    }
    private void showJsonInboxMenu(){
        if(readingJsonInbox)return;
        new android.app.AlertDialog.Builder(this).setTitle("JSON yükle ve kaydet")
            .setItems(new String[]{"JSON dosyası seç (tek / çoklu)","Kayıtlı JSON raporları","Son yayın kataloğu sonucu"},(d,i)->{
                if(i==0){
                    if(!bulkReady())return;
                    try{Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);
                        startActivityForResult(pick,JSON_INBOX_PICK);
                    }catch(Exception e){Toast.makeText(this,"Dosya seçici açılamadı.",Toast.LENGTH_SHORT).show();}
                }else if(i==1)showJsonInboxArchive();
                else{String report=bulkCatalogPrefs().getString("last_report","");
                    showBulkReport(report.isEmpty()?"Henüz yayın kataloğu işlenmedi.":report);}
            }).setNegativeButton("Kapat",null).show();
    }
    private void readJsonInbox(List<Uri> files){
        if(files.isEmpty()||readingJsonInbox||!bulkReady())return;
        if(files.size()>JSON_INBOX_FILES){
            Toast.makeText(this,"Tek seferde en fazla 20 JSON dosyası seçin.",Toast.LENGTH_LONG).show();return;
        }
        readingJsonInbox=true;preparingScan=true;
        final java.util.concurrent.atomic.AtomicBoolean stopped=new java.util.concurrent.atomic.AtomicBoolean(false);
        final android.app.AlertDialog progress=new android.app.AlertDialog.Builder(this).setTitle("JSON dosyaları okunuyor")
            .setMessage("Dosya türleri tanınıyor...").setCancelable(false).setNegativeButton("Durdur",null).create();
        progress.show();
        Button stopButton=progress.getButton(android.app.AlertDialog.BUTTON_NEGATIVE);
        stopButton.setOnClickListener(v->{stopped.set(true);stopButton.setEnabled(false);progress.setMessage("İptal ediliyor...");});
        new Thread(()->{
            int added=0,repeated=0,rejected=0,full=0;long bytesUsed=0;
            ArrayList<Uri> candidates=new ArrayList<>();
            StringBuilder filesReport=new StringBuilder();
            boolean savedOk=false;
            try{
                JSONArray archive=jsonInboxReadArchive();
                HashSet<String> ids=new HashSet<>();
                for(int i=0;i<archive.length();i++)ids.add(archive.getJSONObject(i).getString("id"));
                for(int i=0;i<files.size();i++){
                    if(stopped.get()||isDestroyed()||isFinishing())throw new IOException("İptal");
                    final int n=i+1;Uri uri=files.get(i);
                    String label=jsonInboxLabel(uri,n);
                    runOnUiThread(()->{if(!isDestroyed()&&progress.isShowing()&&!stopped.get())progress.setMessage("Dosya "+n+"/"+files.size());});
                    try{
                        long remaining=BULK_BYTES_LIMIT-bytesUsed;
                        if(remaining<=0)throw new IOException("Toplam boyut");
                        byte[] bytes;
                        try(InputStream in=getContentResolver().openInputStream(uri)){
                            if(in==null)throw new IOException("Dosya");
                            bytes=bounded(in,(int)Math.min(EXTRA_CATALOG_LIMIT,remaining));
                        }
                        bytesUsed+=bytes.length;
                        String hash=jsonInboxHash(bytes);
                        JsonInboxInfo info=classifyJsonInbox(new String(bytes,StandardCharsets.UTF_8));
                        String status;
                        if(ids.contains(hash)){repeated++;status="Önceden kayıtlı";}
                        else if(archive.length()>=JSON_INBOX_CAP){full++;status="Arşiv dolu; kaydedilmedi";}
                        else{
                            JSONObject row=new JSONObject().put("id",hash).put("label",label).put("kind",info.kind)
                                .put("report",info.report).put("date",new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm",Locale.ROOT).format(new Date()));
                            archive.put(row);ids.add(hash);added++;status="Rapor hazır";
                        }
                        // Duplicate catalog reports may be retried explicitly; the channel
                        // importer performs its own independent URL deduplication.
                        if(info.publisherCandidate)candidates.add(uri);
                        filesReport.append("\n• ").append(label).append("\n  ").append(info.kind).append(" — ").append(status);
                    }catch(Exception e){
                        rejected++;filesReport.append("\n• ").append(label).append(" — okunamadı veya desteklenmeyen biçim");
                    }
                }
                if(!stopped.get()&&!isDestroyed()&&!isFinishing())savedOk=added==0||jsonInboxPrefs().edit().putString("reports",archive.toString()).commit();
            }catch(Exception ignored){}
            final boolean ok=savedOk;
            final String report="Seçilen dosya: "+files.size()+"\nYeni kayıtlı rapor: "+(ok?added:0)
                +"\nÖnceden kayıtlı: "+repeated+"\nOkunamayan / desteklenmeyen: "+rejected
                +"\nArşiv dolu: "+full+"\nYayıncı ön filtresini geçen dosya: "+candidates.size()
                +(ok?"":stopped.get()?"\nİşlem durduruldu; yeni raporlar kaydedilmedi.":"\nArşiv yazılamadı; eski raporlar değişmedi.")+"\n"+filesReport
                +(ok?"\n\nYalnızca raporlar kaydedildi. Kanal kayıtları değişmedi.":"\n\nKanal kayıtları değişmedi.");
            runOnUiThread(()->{
                readingJsonInbox=false;preparingScan=false;
                if(isDestroyed()||isFinishing())return;
                if(progress.isShowing())progress.dismiss();
                android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this).setTitle("JSON yükleme sonucu")
                    .setMessage(report).setNegativeButton("Kapat",null)
                    .setNeutralButton("Kayıtlar",(d,w)->showJsonInboxArchive());
                if(ok&&!candidates.isEmpty())dialog.setPositiveButton("İzinli katalog kontrolü",(d,w)->confirmBulkCatalog(candidates,Collections.emptyList()));
                dialog.show();
            });
        },"DilekciJsonInbox").start();
    }
    private void showJsonInboxArchive(){
        if(readingJsonInbox)return;
        try{
            JSONArray rows=jsonInboxReadArchive();
            if(rows.length()==0){
                new android.app.AlertDialog.Builder(this).setTitle("Kayıtlı JSON raporları")
                    .setMessage("Henüz JSON raporu kaydedilmedi.").setPositiveButton("Tamam",(d,w)->showJsonInboxMenu()).show();return;
            }
            ArrayList<JSONObject> ordered=new ArrayList<>();
            CharSequence[] labels=new CharSequence[rows.length()];
            for(int i=rows.length()-1;i>=0;i--){
                JSONObject row=rows.getJSONObject(i);
                int at=ordered.size();ordered.add(row);
                labels[at]=row.getString("label")+"\n"+row.getString("kind")+" • "+row.getString("date");
            }
            new android.app.AlertDialog.Builder(this).setTitle("Kayıtlı JSON raporları ("+rows.length()+"/"+JSON_INBOX_CAP+")")
                .setItems(labels,(d,i)->showJsonInboxRecord(ordered.get(i)))
                .setNegativeButton("Geri",(d,w)->showJsonInboxMenu()).show();
        }catch(Exception e){
            new android.app.AlertDialog.Builder(this).setTitle("Kayıtlı JSON raporları")
                .setMessage("Arşiv okunamadı. Üzerine yazılmadı.").setPositiveButton("Kapat",null).show();
        }
    }
    private void showJsonInboxRecord(JSONObject row){
        try{
            String label=row.getString("label"),kind=row.getString("kind"),report=row.getString("report"),id=row.getString("id");
            android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this).setTitle(label)
                .setMessage(kind+"\n"+row.getString("date")+"\n\n"+report)
                .setNegativeButton("Geri",(d,w)->showJsonInboxArchive())
                .setNeutralButton("Raporu sil",(d,w)->new android.app.AlertDialog.Builder(this)
                    .setTitle("JSON raporunu sil")
                    .setMessage("Yalnızca bu arşiv raporu silinecek. Asıl JSON, kanallar ve diğer kayıtlar korunacak.")
                    .setNegativeButton("İptal",(a,b)->showJsonInboxRecord(row))
                    .setPositiveButton("Sil",(a,b)->deleteJsonInboxReport(id)).show());
            // Existing shared-summary workflow remains explicit. A test report does not
            // automatically overwrite an earlier shared report or connected document.
            if("İnceleme envanteri".equals(kind))dialog.setPositiveButton("Ortak özete hazırla",(d,w)->
                new android.app.AlertDialog.Builder(this).setTitle("Ortak özet için seç")
                    .setMessage("Bu inceleme özeti mevcut yerel inceleme raporu olarak seçilecek. Arşivdeki diğer raporlar ve bağlı ortak dosya değişmeyecek.")
                    .setNegativeButton("İptal",(a,b)->showJsonInboxRecord(row))
                    .setPositiveButton("Seç",(a,b)->{
                        boolean ok=false;
                        try{makeSharedReviewSummary(report);ok=reviewInventoryPrefs().edit().putString("report",report).commit();}catch(Exception ignored){}
                        Toast.makeText(this,ok?"Özet hazır. Ortak özet dosyası oluştur seçeneğini kullanabilirsiniz.":"Özet hazırlanamadı.",Toast.LENGTH_LONG).show();
                        showJsonInboxArchive();
                    }).show());
            dialog.show();
        }catch(Exception e){showJsonInboxArchive();}
    }
    private void deleteJsonInboxReport(String id){
        if(readingJsonInbox)return;
        boolean ok=false;
        try{
            JSONArray old=jsonInboxReadArchive(),next=new JSONArray();
            for(int i=0;i<old.length();i++){
                JSONObject row=old.getJSONObject(i);
                if(!id.equals(row.getString("id")))next.put(row);
            }
            ok=jsonInboxPrefs().edit().putString("reports",next.toString()).commit();
        }catch(Exception ignored){}
        Toast.makeText(this,ok?"Rapor silindi.":"Rapor silinemedi.",Toast.LENGTH_SHORT).show();showJsonInboxArchive();
    }

    private void showCatalogFileMenu(){
        String[] options={"İzinli JSON kaynak kataloğu yükle","World TV envanterini karşılaştır","Son kayıtlı karşılaştırma","Scanner envanterini dışa aktar","Ek inceleme envanterini oku","Son ek envanter raporu","Ortak özet dosyası oluştur","Ortak özet bağlantısını kaldır","Ortak yayıncı kaynak dizini (JSON)","Dünya geneli toplu katalog","JSON yükle ve kaydet"};
        new android.app.AlertDialog.Builder(this).setTitle("Katalog dosyası")
            .setItems(options,(d,i)->{
                if(i==10){showJsonInboxMenu();return;}
                if(i==9){showBulkCatalogMenu();return;}
                if(i==3){showScannerInventoryExport();return;}
                if(i==5){showSavedReviewInventory();return;}
                if(i==6){createSharedReviewDocument();return;}
                if(i==7){disconnectSharedReviewDocument();return;}
                if(i==8){showPublisherDirectory();return;}
                if(i==2){
                    String saved=worldCatalogInventoryPrefs().getString("report","");
                    new android.app.AlertDialog.Builder(this).setTitle("Kayıtlı karşılaştırma")
                        .setMessage(saved.isEmpty()?"Henüz karşılaştırma kaydedilmedi.":saved)
                        .setPositiveButton("Tamam",(dialog,w)->showCatalogFileMenu()).show();
                    return;
                }
                try{
                    Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    pick.addCategory(Intent.CATEGORY_OPENABLE);pick.setType("*/*");
                    startActivityForResult(pick,i==0?62:i==4?64:63);
                }catch(Exception e){Toast.makeText(this,"Dosya seçici açılamadı.",Toast.LENGTH_LONG).show();}
            }).setNegativeButton("Geri",(d,w)->showExtraCatalogs()).show();
    }
    // Review-only inventory, not a source catalog. No addresses, executable
    // code or permissions are accepted or imported into the channel system.
    private android.content.SharedPreferences reviewInventoryPrefs(){
        return getSharedPreferences("review_inventory_summary_v1",MODE_PRIVATE);
    }
    private void showSavedReviewInventory(){
        String report=reviewInventoryPrefs().getString("report","");
        new android.app.AlertDialog.Builder(this).setTitle("Son ek envanter raporu")
            .setMessage(report.isEmpty()?"Henüz ek envanter raporu kaydedilmedi.":report)
            .setPositiveButton("Tamam",(d,w)->showCatalogFileMenu()).show();
    }
    private boolean inspectingReviewInventory=false;
    private void inspectReviewInventory(Uri uri){
        if(inspectingReviewInventory)return;
        inspectingReviewInventory=true;
        new Thread(()->{
            String summary=null;
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("Dosya okunamadı");
                summary=summarizeReviewInventory(new String(bounded(in,64*1024),StandardCharsets.UTF_8).replaceFirst("^\uFEFF",""));
            }catch(Exception ignored){}
            final String report=summary;
            runOnUiThread(()->{
                inspectingReviewInventory=false;
                if(isFinishing()||isDestroyed())return;
                android.app.AlertDialog.Builder dialog=new android.app.AlertDialog.Builder(this)
                    .setTitle("Ek inceleme envanteri");
                if(report==null){
                    dialog.setMessage("Geçersiz inceleme envanteri. Yalnızca adres ve kod içermeyen v1 dosyası kabul edilir. Kayıtlar değiştirilmedi.")
                        .setPositiveButton("Tamam",(d,w)->showCatalogFileMenu()).show();
                }else{
                    dialog.setMessage(report).setNegativeButton("Kapat",(d,w)->showCatalogFileMenu())
                        .setPositiveButton("Raporu kaydet",(d,w)->{
                            boolean ok=reviewInventoryPrefs().edit().putString("report",report).commit();
                            Toast.makeText(this,ok?"Yalnızca özet rapor kaydedildi.":"Rapor kaydedilemedi.",Toast.LENGTH_LONG).show();
                            if(ok&&!reviewInventoryPrefs().getString("shared_summary_uri","").isEmpty()){
                                publishReviewSummary(Uri.parse(reviewInventoryPrefs().getString("shared_summary_uri","")),false,0);
                            }else showCatalogFileMenu();
                        }).show();
                }
            });
        },"ReviewInventory").start();
    }
    private String summarizeReviewInventory(String raw)throws Exception{
        JSONObject root=new JSONObject(raw);
        if(root.length()!=7||!"dilekci.catalog.review_inventory.v1".equals(root.optString("schema"))
            ||!"shared_review".equals(root.optString("application"))||!"metadata_only".equals(root.optString("purpose"))
            ||!Boolean.FALSE.equals(root.opt("rights_verified"))||!Boolean.FALSE.equals(root.opt("content_verified")))throw new IOException("Biçim");
        JSONArray rows=root.getJSONArray("entries");
        if(rows.length()>250||!(root.opt("entry_count") instanceof Number)||root.getDouble("entry_count")!=rows.length())throw new IOException("Sayı");
        int plugins=0,addons=0,repos=0,duplicates=0;
        HashSet<String> names=new HashSet<>();
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.getJSONObject(i);
            if(row.length()!=7||!"review_only".equals(row.optString("state"))
                ||!Boolean.FALSE.equals(row.opt("rights_verified"))||!Boolean.FALSE.equals(row.opt("content_verified")))throw new IOException("Kayıt");
            if(!(row.opt("name") instanceof String)||!(row.opt("category") instanceof String))throw new IOException("Etiket");
            String name=row.getString("name").trim(),category=row.getString("category").trim();
            if(name.isEmpty()||name.length()>100||category.length()>100||name.contains("://")||category.contains("://"))throw new IOException("Etiket");
            String platform=row.getString("platform"),kind=row.getString("kind");
            if("nuvio".equals(platform)&&"plugin".equals(kind))plugins++;
            else if("nuvio".equals(platform)&&"addon".equals(kind))addons++;
            else if("cloudstream".equals(platform)&&"repository".equals(kind))repos++;
            else throw new IOException("Tür");
            if(!names.add(name.toLowerCase(Locale.ROOT)))duplicates++;
        }
        return "Toplam inceleme kaydı: "+rows.length()+"\nNuvio Plugin: "+plugins+"\nNuvio Addon: "+addons
            +"\nCloudStream depo: "+repos+"\nTekrarlanan ad: "+duplicates
            +"\n\nYalnızca özet envanter. Yayın izni, içerik uygunluğu veya oynatma doğrulanmadı. Hiçbir kaynak etkinleştirilmedi; kanal kayıtları değiştirilmedi.";
    }

    // Same-device SAF summary document. Only numeric aggregate values leave this app.
    private boolean publishingReviewSummary=false;
    private JSONObject makeSharedReviewSummary(String report)throws Exception{
        String[] lines=report.split("\n",6);
        if(lines.length!=6)throw new IOException("Özet");
        String[] labels={"Toplam inceleme kaydı: ","Nuvio Plugin: ","Nuvio Addon: ","CloudStream depo: ","Tekrarlanan ad: "};
        int[] values=new int[5];
        for(int i=0;i<5;i++){
            if(!lines[i].startsWith(labels[i]))throw new IOException("Özet");
            String digits=lines[i].substring(labels[i].length());
            if(!digits.matches("[0-9]{1,3}"))throw new IOException("Sayı");
            values[i]=Integer.parseInt(digits);
        }
        if(values[0]>250||values[1]+values[2]+values[3]!=values[0]||values[4]>values[0])throw new IOException("Sayı");
        return new JSONObject().put("schema","dilekci.review.summary.v1").put("total",values[0])
            .put("plugins",values[1]).put("addons",values[2]).put("repositories",values[3])
            .put("duplicates",values[4]).put("rights_verified",false).put("content_verified",false);
    }
    private void validateSharedReviewSummary(JSONObject obj)throws Exception{
        if(obj.length()!=8||!"dilekci.review.summary.v1".equals(obj.optString("schema"))
            ||!Boolean.FALSE.equals(obj.opt("rights_verified"))||!Boolean.FALSE.equals(obj.opt("content_verified")))throw new IOException("Biçim");
        String[] keys={"total","plugins","addons","repositories","duplicates"};
        int[] n=new int[5];
        for(int i=0;i<5;i++){
            Object value=obj.opt(keys[i]);
            if(!(value instanceof Number))throw new IOException("Sayı");
            double d=((Number)value).doubleValue();
            if(d<0||d>250||d!=Math.floor(d))throw new IOException("Sayı");
            n[i]=(int)d;
        }
        if(n[1]+n[2]+n[3]!=n[0]||n[4]>n[0])throw new IOException("Sayı");
    }
    private void createSharedReviewDocument(){
        if(publishingReviewSummary)return;
        try{
            makeSharedReviewSummary(reviewInventoryPrefs().getString("report",""));
            Intent pick=new Intent(Intent.ACTION_CREATE_DOCUMENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);pick.setType("application/json");
            pick.putExtra(Intent.EXTRA_TITLE,"Dilekci_Ortak_Inceleme_Ozeti.json");
            pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
            startActivityForResult(pick,65);
        }catch(Exception e){Toast.makeText(this,"Önce geçerli bir inceleme raporu kaydedin veya dosya seçiciyi kontrol edin.",Toast.LENGTH_LONG).show();showCatalogFileMenu();}
    }
    private void disconnectSharedReviewDocument(){
        if(publishingReviewSummary)return;
        new android.app.AlertDialog.Builder(this).setTitle("Ortak özet bağlantısı")
            .setMessage("Bağlantı kaldırılacak. Ortak dosya ve yerel kayıtlar silinmeyecek.")
            .setNegativeButton("İptal",(d,w)->showCatalogFileMenu())
            .setPositiveButton("Bağlantıyı kaldır",(d,w)->{
                String old=reviewInventoryPrefs().getString("shared_summary_uri","");
                if(reviewInventoryPrefs().edit().remove("shared_summary_uri").commit()&&!old.isEmpty()){
                    try{getContentResolver().releasePersistableUriPermission(Uri.parse(old),Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);}catch(Exception ignored){}
                }
                showCatalogFileMenu();
            }).show();
    }
    private void publishReviewSummary(Uri uri,boolean create,int flags){
        if(publishingReviewSummary)return;
        publishingReviewSummary=true;
        final String report=reviewInventoryPrefs().getString("report","");
        final String old=reviewInventoryPrefs().getString("shared_summary_uri","");
        new Thread(()->{
            boolean ok=false,acquired=false;
            final int access=Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
            try{
                JSONObject obj=makeSharedReviewSummary(report);
                validateSharedReviewSummary(obj);
                if(!"content".equals(uri.getScheme()))throw new IOException("Dosya");
                if(create){
                    if((flags&access)!=access)throw new IOException("İzin");
                    getContentResolver().takePersistableUriPermission(uri,access);
                    acquired=true;
                }else{
                    // Never overwrite a document that is no longer our numeric summary.
                    try(InputStream in=getContentResolver().openInputStream(uri)){
                        if(in==null)throw new IOException("Dosya");
                        validateSharedReviewSummary(new JSONObject(new String(bounded(in,4096),StandardCharsets.UTF_8)));
                    }
                }
                try(OutputStream out=getContentResolver().openOutputStream(uri,"rwt")){
                    if(out==null)throw new IOException("Dosya");
                    out.write(obj.toString(2).getBytes(StandardCharsets.UTF_8));out.flush();
                }
                try(InputStream in=getContentResolver().openInputStream(uri)){
                    if(in==null)throw new IOException("Dosya");
                    JSONObject check=new JSONObject(new String(bounded(in,4096),StandardCharsets.UTF_8));
                    validateSharedReviewSummary(check);
                    for(String key:Arrays.asList("total","plugins","addons","repositories","duplicates"))
                        if(obj.getInt(key)!=check.getInt(key))throw new IOException("Doğrulama");
                }
                if(create&&!reviewInventoryPrefs().edit().putString("shared_summary_uri",uri.toString()).commit())throw new IOException("Bağlantı");
                ok=true;
                if(create&&!old.isEmpty()&&!old.equals(uri.toString()))
                    try{getContentResolver().releasePersistableUriPermission(Uri.parse(old),access);}catch(Exception ignored){}
            }catch(Exception ignored){
                if(create&&acquired&&!old.equals(uri.toString()))
                    try{getContentResolver().releasePersistableUriPermission(uri,access);}catch(Exception ignored2){}
            }
            final boolean success=ok;
            runOnUiThread(()->{
                publishingReviewSummary=false;
                if(isDestroyed()||isFinishing())return;
                new android.app.AlertDialog.Builder(this).setTitle("Ortak inceleme özeti")
                    .setMessage(success?"Ortak JSON özet dosyası güncellendi.\nYalnızca sayısal özet yazıldı. Sonraki rapor kaydında aynı dosya güncellenecek.":"Ortak dosya güncellenemedi. Yerel rapor korundu. Gerekirse yeni bir ortak dosya oluşturun.")
                    .setPositiveButton("Tamam",(d,w)->showCatalogFileMenu()).show();
            });
        },"SharedReviewSummary").start();
    }

    private LinkedHashMap<String,String> scannerInventoryFamilies(){
        LinkedHashMap<String,String> families=new LinkedHashMap<>();
        for(String name:Arrays.asList("IPTV-ORG","Broadcast Atlas","Nexonic IPTV","FreecastHub"))families.put(name,"ALL");
        families.put("TDTChannels","ES");families.put("Teleonline","ES");
        return families;
    }
    // Metadata only: no stream addresses, API keys or custom source URLs are exported.
    private void showScannerInventoryExport(){
        LinkedHashMap<String,String> families=scannerInventoryFamilies();
        StringBuilder preview=new StringBuilder("Yerleşik katalog aileleri: ").append(families.size());
        for(Map.Entry<String,String> entry:families.entrySet())preview.append("\n • ").append(entry.getKey()).append(" (").append(entry.getValue()).append(")");
        preview.append("\n\nES kapsamı sınırlı testtir. Yalnızca katalog adı, ülke kapsamı ve kayıt durumu aktarılır. Yayın izni veya oynatma doğrulanmış değildir.");
        new android.app.AlertDialog.Builder(this).setTitle("Scanner katalog envanteri").setMessage(preview.toString())
            .setNegativeButton("Geri",(d,w)->showCatalogFileMenu())
            .setPositiveButton("JSON dışa aktar",(d,w)->exportScannerInventory()).show();
    }
    private boolean exportingScannerInventory=false;
    private void exportScannerInventory(){
        if(exportingScannerInventory)return;
        if(android.os.Build.VERSION.SDK_INT<29){
            Toast.makeText(this,"Bu dışa aktarım Android 10 ve üzerini gerektirir.",Toast.LENGTH_LONG).show();return;
        }
        exportingScannerInventory=true;
        new Thread(()->{
            String name="Dilekci_Scanner_Katalog_Envanteri_"+System.currentTimeMillis()+"_"+UUID.randomUUID().toString().substring(0,8)+".json";
            Uri created=null;boolean success=false;
            android.content.ContentResolver resolver=getApplicationContext().getContentResolver();
            try{
                JSONArray rows=new JSONArray();
                for(Map.Entry<String,String> entry:scannerInventoryFamilies().entrySet()){
                    rows.put(new JSONObject().put("name",entry.getKey()).put("scope",entry.getValue()).put("state","builtin").put("rights_verified",false));
                }
                File[] files=extraCatalogDirectory().listFiles((parent,n)->n.endsWith(".json"));
                int other=extraCatalogPrefs().getStringSet("urls",Collections.emptySet()).size()+(files==null?0:files.length);
                String json=new JSONObject().put("schema","dilekci.catalog.inventory.v1").put("application","scanner")
                    .put("catalogs",rows).put("other_saved_count",other).put("rights_verified",false).toString(2);
                android.content.ContentValues values=new android.content.ContentValues();
                values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,name);
                values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"application/json");
                values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS+"/Dilekci_AI/");
                values.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
                created=resolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
                if(created==null)throw new IOException("Dosya oluşturulamadı");
                try(OutputStream out=resolver.openOutputStream(created,"w")){
                    if(out==null)throw new IOException("Dosya açılamadı");
                    out.write(json.getBytes(StandardCharsets.UTF_8));
                }
                android.content.ContentValues ready=new android.content.ContentValues();
                ready.put(android.provider.MediaStore.MediaColumns.IS_PENDING,0);
                if(resolver.update(created,ready,null,null)!=1)throw new IOException("Dosya yayınlanamadı");
                success=true;
            }catch(Exception e){
                if(created!=null)try{resolver.delete(created,null,null);}catch(Exception ignored){}
            }
            final boolean ok=success;
            runOnUiThread(()->{
                exportingScannerInventory=false;
                if(isDestroyed()||isFinishing())return;
                new android.app.AlertDialog.Builder(this).setTitle("Scanner katalog envanteri")
                    .setMessage(ok?"İndirilenler/Dilekci_AI/\n"+name+"\n\nYalnızca katalog bilgileri kaydedildi.":"JSON kaydedilemedi. Mevcut kayıtlar değiştirilmedi.")
                    .setPositiveButton("Tamam",(d,w)->showCatalogFileMenu()).show();
            });
        },"ScannerCatalogExport").start();
    }
    private boolean importingWorldInventory=false;
    private void importWorldCatalogInventory(Uri uri){
        if(importingWorldInventory)return;
        importingWorldInventory=true;
        new Thread(()->{
            String report=null;
            try(InputStream in=getContentResolver().openInputStream(uri)){
                if(in==null)throw new IOException("Dosya açılamadı");
                report=compareWorldCatalogInventory(new String(bounded(in,32*1024),StandardCharsets.UTF_8).replaceFirst("^\\uFEFF",""));
            }catch(Exception ignored){}
            final String comparison=report;
            runOnUiThread(()->{
                importingWorldInventory=false;
                if(isFinishing()||isDestroyed())return;
                if(comparison==null){
                    new android.app.AlertDialog.Builder(this).setTitle("Envanter okunamadı")
                        .setMessage("World TV envanteri v1 biçiminde, en fazla 32 KB olan bir dosya seçin. Mevcut kayıtlar değiştirilmedi.")
                        .setPositiveButton("Tamam",(d,w)->showCatalogFileMenu()).show();
                    return;
                }
                new android.app.AlertDialog.Builder(this).setTitle("Ortak katalog karşılaştırması").setMessage(comparison)
                    .setNegativeButton("Kapat",null)
                    .setPositiveButton("Raporu kaydet",(d,w)->{
                        boolean ok=worldCatalogInventoryPrefs().edit().putString("report",comparison).commit();
                        Toast.makeText(this,ok?"Yalnızca karşılaştırma raporu kaydedildi.":"Rapor kaydedilemedi.",Toast.LENGTH_LONG).show();
                    }).show();
            });
        },"WorldCatalogInventory").start();
    }
    private String compareWorldCatalogInventory(String json)throws Exception{
        JSONObject root=new JSONObject(json);
        if(root.length()!=5||!"dilekci.catalog.inventory.v1".equals(root.optString("schema"))
            ||!"worldtv".equals(root.optString("application"))||!Boolean.FALSE.equals(root.opt("rights_verified"))
            ||!(root.opt("other_saved_count") instanceof Number))throw new IOException("Biçim");
        int other=root.getInt("other_saved_count");
        if(other<0||other>40||root.getDouble("other_saved_count")!=other)throw new IOException("Sayı");
        JSONArray rows=root.getJSONArray("catalogs");
        LinkedHashMap<String,String> known=new LinkedHashMap<>();
        for(String name:Arrays.asList("IPTV-ORG","Doubo","Broadcast Atlas","Teleonline","Free-TV","Nexonic IPTV","FreecastHub"))known.put(name,"ALL");
        known.put("TDTChannels","ES");known.put("Kodinerds","DE,AT,CH");known.put("IPTV-COM","BR");
        known.put("ColdOpen","ALL");known.put("M3UPT","PT");
        if(rows.length()<1||rows.length()>known.size())throw new IOException("Satır sayısı");
        Set<String> local=scannerInventoryFamilies().keySet();
        Set<String> seen=new HashSet<>(),configured=new HashSet<>();
        ArrayList<String> shared=new ArrayList<>(),missing=new ArrayList<>(),pending=new ArrayList<>(),scannerOnly=new ArrayList<>();
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.getJSONObject(i);
            String name=row.getString("name"),scope=row.getString("scope"),state=row.getString("state");
            if(row.length()!=4||!known.containsKey(name)||!known.get(name).equals(scope)||!seen.add(name)
                ||!Boolean.FALSE.equals(row.opt("rights_verified")))throw new IOException("Katalog alanı");
            boolean extra="ColdOpen".equals(name)||"M3UPT".equals(name);
            if(extra?(!"registered".equals(state)&&!"pending".equals(state)):!"builtin".equals(state))throw new IOException("Kayıt durumu");
            if("pending".equals(state)){pending.add(name);continue;}
            configured.add(name);
            if(local.contains(name))shared.add(name+("TDTChannels".equals(name)||"Teleonline".equals(name)?" (Scanner: sınırlı ES testi)":""));
            else missing.add(name);
        }
        for(String name:local)if(!configured.contains(name))scannerOnly.add(name);
        StringBuilder report=new StringBuilder("World TV kayıtlı/yerleşik aile: ").append(configured.size())
            .append("\nScanner yerleşik aile: ").append(local.size())
            .append("\nOrtak aile: ").append(shared.size())
            .append("\nYalnızca World TV: ").append(missing.size())
            .append("\nYalnızca Scanner: ").append(scannerOnly.size())
            .append("\nWorld TV bekleyen aday: ").append(pending.size())
            .append("\nDiğer World TV katalog sayısı: ").append(other);
        report.append("\n\nOrtak aileler:");
        for(String name:shared)report.append("\n • ").append(name);
        report.append("\n\nİnceleme bekleyen farklı aileler:");
        for(String name:missing)report.append("\n • ").append(name);
        if(!pending.isEmpty()){report.append("\nBekleyen adaylar:");for(String name:pending)report.append("\n • ").append(name);}
        if(!scannerOnly.isEmpty()){report.append("\nYalnızca Scanner:");for(String name:scannerOnly)report.append("\n • ").append(name);}
        return report.append("\n\nYalnızca envanter karşılaştırmasıdır. Yayın izni veya oynatma doğrulanmadı. Hiçbir kaynak etkinleştirilmedi, kanal kayıtları değiştirilmedi.").toString();
    }

    private static final int EXTRA_CATALOG_LIMIT=8*1024*1024;
    private boolean importingExtraCatalog=false;
    private File extraCatalogDirectory(){return new File(getFilesDir(),"approved_local_catalogs_v10");}

    private void importExtraCatalogFile(Uri uri){
        if(importingExtraCatalog){Toast.makeText(this,"Katalog yükleniyor.",Toast.LENGTH_SHORT).show();return;}
        importingExtraCatalog=true;
        Toast.makeText(this,"JSON katalog kontrol ediliyor...",Toast.LENGTH_SHORT).show();
        new Thread(()->{
            String message;
            try{
                byte[] bytes;
                try(InputStream in=getContentResolver().openInputStream(uri)){
                    if(in==null)throw new IOException("Dosya açılamadı.");
                    bytes=bounded(in,EXTRA_CATALOG_LIMIT);
                }
                JSONArray rows=new JSONArray(new String(bytes,StandardCharsets.UTF_8).replaceFirst("^\\uFEFF",""));
                JSONArray accepted=new JSONArray();
                HashSet<String> seen=new HashSet<>();
                for(int i=0;i<rows.length();i++){
                    JSONObject row=rows.optJSONObject(i);
                    // Missing, non-boolean and adult-content flags are rejected for local files.
                    if(row==null||!Boolean.FALSE.equals(row.opt("is_nsfw"))||!Boolean.TRUE.equals(row.opt("authorized")))continue;
                    String url=approvedExtraCatalogUrl(row,"*");
                    if(url==null||!validStream(url)||!seen.add(url))continue;
                    accepted.put(new JSONObject().put("country",row.optString("country")).put("name",row.optString("name"))
                        .put("website",row.optString("website")).put("url",url).put("is_nsfw",false).put("authorized",true));
                }
                if(accepted.length()==0)throw new IOException("Uygun izinli kayıt yok.");
                byte[] clean=accepted.toString().getBytes(StandardCharsets.UTF_8);
                if(clean.length>EXTRA_CATALOG_LIMIT)throw new IOException("Boyut sınırı.");
                byte[] digest=java.security.MessageDigest.getInstance("SHA-256").digest(clean);
                StringBuilder key=new StringBuilder();
                for(byte b:digest)key.append(String.format(Locale.ROOT,"%02x",b&255));
                File directory=extraCatalogDirectory();
                if(!directory.isDirectory()&&!directory.mkdirs()&&!directory.isDirectory())throw new IOException("Katalog klasörü açılamadı.");
                File destination=new File(directory,key.toString()+".json");
                if(!destination.isFile()){
                    android.util.AtomicFile target=new android.util.AtomicFile(destination);
                    FileOutputStream out=null;
                    try{out=target.startWrite();out.write(clean);target.finishWrite(out);out=null;}
                    catch(Exception e){if(out!=null)target.failWrite(out);throw e;}
                }
                message="Yerel katalog kaydedildi: "+accepted.length()+" uygun kayıt. Sonraki ülke aramasında kullanılacak.";
            }catch(Exception e){message="JSON katalog yüklenemedi. Dosya biçimini, izin alanlarını ve 8 MB sınırını kontrol edin.";}
            final String report=message;
            runOnUiThread(()->{
                importingExtraCatalog=false;
                if(!isFinishing()&&!isDestroyed()){Toast.makeText(this,report,Toast.LENGTH_LONG).show();}
            });
        },"DilekciLocalCatalog").start();
    }

    // Independent metadata lookup: never imports streams from Wikidata.
    private String discoverPublisherMetadata(String country){
        HttpsURLConnection c=null;
        try{
            android.content.SharedPreferences meta=getSharedPreferences("wikidata_metadata_v10",MODE_PRIVATE);
            String cursorKey="offset_"+country;
            int offset=Math.max(0,meta.getInt(cursorKey,0));
            String filter="*".equals(country)?"":" VALUES ?iso { \""+country+"\" } ";
            String query="PREFIX wdt: <http://www.wikidata.org/prop/direct/> PREFIX wd: <http://www.wikidata.org/entity/> SELECT DISTINCT ?station ?site ?iso WHERE { "+filter+" ?station wdt:P31 wd:Q2001305; wdt:P856 ?site; wdt:P17 ?nation. ?nation wdt:P297 ?iso. } ORDER BY ?station ?site ?iso LIMIT 500 OFFSET "+offset;
            c=(HttpsURLConnection)new URL("https://query-next.wikidata.org/sparql?timeout=10s&query="+Uri.encode(query)).openConnection();
            c.setInstanceFollowRedirects(false);c.setConnectTimeout(5000);c.setReadTimeout(15000);
            c.setRequestProperty("Accept","application/sparql-results+json");
            c.setRequestProperty("User-Agent","DilekciScanner/10 (https://github.com/hajdajm99-droid/Dilekci-IPTV-Scanner-AI-Pro)");
            int http=c.getResponseCode();if(http!=200)return " | Wikidata HTTP "+http;
            JSONArray rows;
            try(InputStream in=c.getInputStream()){rows=new JSONObject(new String(bounded(in,2*1024*1024),StandardCharsets.UTF_8)).getJSONObject("results").getJSONArray("bindings");}
            Set<String> sites=new HashSet<>();
            for(int i=0;i<rows.length();i++){
                JSONObject row=rows.optJSONObject(i);if(row==null)continue;
                JSONObject site=row.optJSONObject("site");if(site==null)continue;
                try{URL u=new URL(site.optString("value"));if("https".equals(u.getProtocol())&&u.getUserInfo()==null&&!u.getHost().isEmpty())sites.add(u.toExternalForm());}catch(Exception ignored){}
            }
            Set<String> history=new HashSet<>(meta.getStringSet("sites_"+country,Collections.emptySet()));
            int before=history.size();history.addAll(sites);
            int next=rows.length()<500?0:offset+rows.length();
            boolean stored=meta.edit().putInt(cursorKey,next).putStringSet("sites_"+country,history).commit();
            return " | Wikidata: "+sites.size()+" site adayı | Yeni site: "+(history.size()-before)+" | Toplam site: "+history.size()+" | Başlangıç: "+offset+" (yayın izni doğrulanmadı)"+(stored?"":" | Geçmiş kaydedilemedi");
        }catch(Exception e){return " | Wikidata erişim hatası";}finally{if(c!=null)c.disconnect();}
    }
    private String extraCatalogReport="";
    private void discoverExtraCatalogs(String country,LinkedHashMap<String,String> found){
        ArrayList<String> sources=new ArrayList<>(extraCatalogPrefs().getStringSet("urls",Collections.emptySet()));
        Collections.sort(sources);
        int ok=0,failed=0;
        for(String source:sources){
            if(isDestroyed()||isFinishing())break;
            HttpsURLConnection c=null;
            try{
                c=(HttpsURLConnection)new URL(source).openConnection();
                c.setInstanceFollowRedirects(false);c.setConnectTimeout(5000);c.setReadTimeout(5000);
                if(c.getResponseCode()!=200)throw new IOException();
                JSONArray rows;
                try(InputStream in=c.getInputStream()){rows=new JSONArray(new String(bounded(in,8*1024*1024),StandardCharsets.UTF_8));}
                addApprovedExtraRows(rows,country,found);
                ok++;
            }catch(Exception e){failed++;}finally{if(c!=null)c.disconnect();}
        }
        extraCatalogReport=" | Ek katalog: "+ok+"/"+sources.size()+" | Hata: "+failed;
        File[] local=extraCatalogDirectory().listFiles((dir,name)->name.endsWith(".json"));
        if(local==null||local.length==0)return;
        Arrays.sort(local,Comparator.comparing(File::getName));
        int localOK=0,localFailed=0;
        for(File file:local){
            if(isDestroyed()||isFinishing())break;
            try(FileInputStream in=new android.util.AtomicFile(file).openRead()){
                JSONArray rows=new JSONArray(new String(bounded(in,EXTRA_CATALOG_LIMIT),StandardCharsets.UTF_8));
                addApprovedExtraRows(rows,country,found);localOK++;
            }catch(Exception e){localFailed++;}
        }
        extraCatalogReport+=" | Yerel katalog: "+localOK+"/"+local.length+" | Hata: "+localFailed;
    }

    private String approvedExtraCatalogUrl(JSONObject row,String country){
        if(row==null||row.optBoolean("is_nsfw",true)||!row.optBoolean("authorized",false))return null;
        String nation=row.optString("country"),name=row.optString("name");
        if(!Arrays.asList(Locale.getISOCountries()).contains(nation)||name.trim().isEmpty()||(!"*".equals(country)&&!country.equals(nation)))return null;
        try{
            URL u=new URL(row.optString("url")),site=new URL(row.optString("website"));
            String host=site.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www[.]","");
            String h=u.getHost().toLowerCase(Locale.ROOT);
            if(!"https".equals(u.getProtocol())||!"https".equals(site.getProtocol())||u.getUserInfo()!=null||host.isEmpty()||!(h.equals(host)||h.endsWith("."+host)))return null;
            return u.toExternalForm();
        }catch(Exception ignored){return null;}
    }

    private void addApprovedExtraRows(JSONArray rows,String country,LinkedHashMap<String,String> found){
        for(int i=0;i<rows.length();i++){
            JSONObject row=rows.optJSONObject(i);
            String url=approvedExtraCatalogUrl(row,country);
            if(url==null)continue;
            String nation=row.optString("country"),name=row.optString("name");
            found.putIfAbsent(url,"*".equals(country)?new Locale("",nation).getDisplayCountry(new Locale("tr","TR"))+" | "+name:name);
        }
    }

    private void discoverPublicPlaylists(String country,LinkedHashMap<String,String> found){
        ArrayList<String[]> sources=new ArrayList<>(Arrays.asList(
            new String[]{"Nexonic", "https://nexonic-technologies.github.io/nexonic-iptv/playlists/verified.m3u"},
            new String[]{"Broadcast Atlas", "https://broadcastatlas.com/official.m3u"},
            new String[]{"FreeCastHub", "https://raw.githubusercontent.com/freecasthub/public-iptv/main/playlist.m3u"}
        ));
        // Shared catalog pilot: public Spanish broadcaster news/children only.
        // Catalog listings are candidates, not proof of stream permission.
        if("ES".equals(country)||"*".equals(country)){
            sources.add(new String[]{"TDTChannels", "https://www.tdtchannels.com/lists/tv.m3u"});
            sources.add(new String[]{"Teleonline", "https://teleonline.github.io/listas/tv.m3u8"});
        }
        for(String[] source:sources){
            boolean shared="TDTChannels".equals(source[0])||"Teleonline".equals(source[0]);
            HttpsURLConnection c=null; int added=0;
            int rows=0,filtered=0,eligibleRows=0,duplicates=0;
            try{
                c=(HttpsURLConnection)new URL(source[1]).openConnection();
                c.setInstanceFollowRedirects(false);c.setConnectTimeout(8000);c.setReadTimeout(15000);
                if(c.getResponseCode()!=200)throw new IOException("HTTP "+c.getResponseCode());
                String data;
                try(InputStream in=c.getInputStream()){data=new String(bounded(in,16*1024*1024),StandardCharsets.UTF_8);}
                if(!data.replaceFirst("^\\uFEFF", "").trim().startsWith("#EXTM3U")||data.contains("#EXT-X-"))throw new IOException("M3U");
                String name=null,nation="",group="";
                for(String raw:data.split("\\r?\\n")){
                    String line=raw.trim();
                    if(line.startsWith("#EXTINF:")){
                        if(shared)rows++;
                        int comma=line.lastIndexOf(',');name=comma<0?null:line.substring(comma+1).trim();
                        nation=playlistAttr(line,"tvg-country").toUpperCase(Locale.ROOT);
                        group=playlistAttr(line,"group-title").toLowerCase(Locale.ROOT);
                    }else if(!line.isEmpty()&&!line.startsWith("#")){
                        if(name!=null&&!name.isEmpty()&&!group.matches(".*(adult|xxx|porn|radio|18\\+).*")){
                            if(shared){
                                // Reject ambiguous titles, other countries, and non-RTVE hosts.
                                if(!sharedSpanishPublicCandidate(name,nation,line)){filtered++;name=null;continue;}
                                eligibleRows++;
                                nation="ES";
                            }
                            if(!Arrays.asList(Locale.getISOCountries()).contains(nation))nation="";
                            if("*".equals(country)||country.equals(nation))try{
                                URL u=new URL(line);
                                if("https".equals(u.getProtocol())&&u.getUserInfo()==null&&u.getQuery()==null&&u.getRef()==null&&!u.getHost().isEmpty()&&u.getPath().toLowerCase(Locale.ROOT).endsWith(".m3u8")){
                                    String label=nation.isEmpty()?"Bilinmeyen ülke":new Locale("",nation).getDisplayCountry(new Locale("tr","TR"));
                                    if(found.putIfAbsent(u.toExternalForm(),"*".equals(country)?label+" | "+name:name)==null)added++;
                                    else if(shared)duplicates++;
                                }
                            }catch(Exception ignored){}
                        }
                        name=null;
                    }
                }
                extraCatalogReport+=" | "+source[0]+": "+added+" ek aday";
                if(shared)extraCatalogReport+=" (okunan: "+rows+", teknik filtreye uyan: "+eligibleRows+", kural reddi: "+filtered+", diğer/eksik: "+Math.max(0,rows-eligibleRows-filtered)+", aynı adres: "+duplicates+")";
            }catch(Exception e){extraCatalogReport+=" | "+source[0]+": erişim/biçim hatası";}
            finally{if(c!=null)c.disconnect();}
        }
    }
    private boolean sharedSpanishPublicCandidate(String name,String nation,String line){
        if(!nation.isEmpty()&&!"ES".equals(nation))return false;
        String title=name.trim().toLowerCase(Locale.ROOT);
        if(!Arrays.asList("canal 24 horas","24 horas","24h","clan","clan internacional","clan international").contains(title))return false;
        try{
            URL u=new URL(line);
            String host=u.getHost().toLowerCase(Locale.ROOT);
            return "https".equals(u.getProtocol())&&(u.getPort()==-1||u.getPort()==443)
                &&u.getUserInfo()==null&&u.getQuery()==null&&u.getRef()==null
                &&(host.equals("rtve.es")||host.endsWith(".rtve.es"))
                &&u.getPath().toLowerCase(Locale.ROOT).endsWith(".m3u8");
        }catch(Exception e){return false;}
    }
    private String playlistAttr(String line,String key){
        java.util.regex.Matcher m=java.util.regex.Pattern.compile("(?:^|\\s)"+key+"=\"([^\"]*)\"").matcher(line);
        return m.find()?m.group(1).trim():"";
    }
    private LinkedHashMap<String,String> reviewedDirectCandidates(String country){
        LinkedHashMap<String,String> found=new LinkedHashMap<>();
        Map<String,String[]> registered=worldTvApprovedSources();
        ArrayList<String> urls=new ArrayList<>(registered.keySet());
        Collections.sort(urls);
        for(String url:urls){
            String[] entry=registered.get(url);
            if(!"*".equals(country)&&!country.equals(entry[1]))continue;
            String name="*".equals(country)?new Locale("",entry[1]).getDisplayCountry(new Locale("tr","TR"))+" | "+entry[0]:entry[0];
            found.put(url,name);
        }
        return found;
    }
    private LinkedHashMap<String,String> discoverStreams(String country) throws Exception {
        LinkedHashMap<String,String> found=reviewedDirectCandidates(country);
        int reviewedCount=found.size();
        JSONArray channels,streams;
        try{channels=catalog("channels");streams=catalog("streams");}
        catch(Exception catalogError){
            if(found.isEmpty())throw catalogError;
            extraCatalogReport=" | Ana katalog erişilemedi | Kayıtlı doğrudan aday: "+reviewedCount+" (henüz test edilmedi)";
            return found;
        }
        Map<String,JSONObject> eligible=new LinkedHashMap<>();
        for(int i=0;i<channels.length();i++){JSONObject ch=channels.optJSONObject(i);if(ch==null||ch.optBoolean("is_nsfw",true)||!ch.isNull("closed"))continue;if(!"*".equals(country)&&!country.equals(ch.optString("country")))continue;eligible.put(ch.optString("id"),ch);}
        for(int i=0;i<streams.length();i++){JSONObject st=streams.optJSONObject(i);if(st==null)continue;JSONObject ch=eligible.get(st.optString("channel"));if(ch==null)continue;String link=st.optString("url");try{URL u=new URL(link), site=new URL(ch.optString("website"));String host=site.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www[.]", "");String h=u.getHost().toLowerCase(Locale.ROOT);if(!"https".equals(u.getProtocol())||u.getUserInfo()!=null||host.isEmpty()||!(h.equals(host)||h.endsWith("."+host)))continue;found.putIfAbsent(link,"*".equals(country)?new Locale("",ch.optString("country")).getDisplayCountry(new Locale("tr","TR"))+" | "+ch.optString("name"):ch.optString("name"));}catch(Exception ignored){}}
        // Rotate through broadcaster websites listed in the catalog, in bounded batches.
        ArrayList<JSONObject> sites=new ArrayList<>(eligible.values());
        sites.sort(Comparator.comparing(ch -> ch.optString("id")));
        LinkedHashMap<String,JSONObject> unique=new LinkedHashMap<>();
        for(JSONObject ch:sites){
            try{
                URL page=new URL(ch.optString("website"));
                if(!"https".equalsIgnoreCase(page.getProtocol())||page.getUserInfo()!=null||page.getHost().isEmpty())continue;
                unique.putIfAbsent(page.toExternalForm(),ch);
            }catch(Exception ignored){}
        }
        // Interleave countries and distinct broadcaster domains before revisiting a country.
        Map<String,ArrayDeque<JSONObject>> byCountry=new TreeMap<>();
        Set<String> domains=new HashSet<>();
        for(JSONObject ch:unique.values()){
            try{
                String nation=ch.optString("country");
                String host=new URL(ch.optString("website")).getHost().toLowerCase(Locale.ROOT).replaceFirst("^www[.]", "");
                if(!domains.add(nation+"|"+host))continue;
                byCountry.computeIfAbsent(nation,k->new ArrayDeque<>()).add(ch);
            }catch(Exception ignored){}
        }
        sites=new ArrayList<>();
        boolean remaining=true;
        while(remaining){
            remaining=false;
            for(ArrayDeque<JSONObject> group:byCountry.values()){
                if(!group.isEmpty()){sites.add(group.removeFirst());remaining=true;}
            }
        }
        android.content.SharedPreferences progress=getSharedPreferences("discovery_sources_v10",MODE_PRIVATE);
        String cursorKey="balanced_cursor_"+country;
        int size=sites.size();
        int start=size==0?0:Math.floorMod(progress.getInt(cursorKey,0),size);
        int limit=Math.min(250,size), attempts=0;
        long deadline=android.os.SystemClock.elapsedRealtime()+180000L;
        Set<String> visitedCountries=new HashSet<>();
        Set<String> previous=new HashSet<>(progress.getStringSet("visited_sites_"+country,Collections.emptySet()));
        Set<String> history=new HashSet<>(previous);
        int ok=0,failed=0,fresh=0;
        for(int offset=0;offset<limit;offset++){
            if(isDestroyed()||isFinishing()||android.os.SystemClock.elapsedRealtime()>=deadline)break;
            JSONObject ch=sites.get((start+offset)%size);
            String nation=ch.optString("country");
            String site=ch.optString("website");
            String nationName=new Locale("",nation).getDisplayCountry(new Locale("tr","TR"));
            visitedCountries.add(nation);
            if(history.add(site))fresh++;
            final int checked=++attempts, nations=visitedCountries.size(), newSites=fresh, successes=ok, failures=failed;
            final String displaySite;
            try { displaySite=new URL(site).getHost(); } catch(Exception e){ throw new IOException("Geçersiz yayıncı adresi",e); }
            runOnUiThread(()->{if(!isDestroyed()&&!isFinishing())result.setText("Yayıncı: "+ch.optString("name")+" | "+nationName+" | "+displaySite+"\nKaynak: "+checked+"/"+limit+" | Farklı ülke: "+nations+"/"+byCountry.size()+"\nAna katalog site adayı: "+size+" | Başlangıç: "+start+" | Yeni denenen: "+newSites+" | Önceden denenen: "+(checked-newSites)+" | HTML başarılı: "+successes+" | Diğer: "+failures);});
            try{
                URL page=new URL(site);
                String name=ch.optString("name");
                if("*".equals(country))name=nationName+" | "+name;
                if(discoverOfficialPage(page,name,found))ok++;else failed++;
            }catch(Exception ignored){failed++;}
        }
        int next=size==0?0:(start+attempts)%size;
        boolean stored=progress.edit().putInt(cursorKey,next).putStringSet("visited_sites_"+country,history).commit();
        String reason=attempts>=limit?"Parti tamamlandı":(isDestroyed()||isFinishing()?"Ekran kapandı":"180 saniye süre sınırı");
        discoverExtraCatalogs(country,found);
        discoverPublicPlaylists(country,found);
        extraCatalogReport+=discoverPublisherMetadata(country);
        extraCatalogReport+=" | Kayıtlı doğrudan aday: "+reviewedCount+" (henüz test edilmedi)";
        extraCatalogReport+="\nAna katalog site adayı: "+size+" | Denenen: "+attempts+" | Farklı ülke: "+visitedCountries.size()+" | Yeni denenen: "+fresh+" | Önceden denenen: "+(attempts-fresh)+" | HTML başarılı: "+ok+" | Diğer: "+failed+" | Başlangıç: "+start+" | Sonraki: "+next+" | Bitiş: "+reason+(stored?"":" | Geçmiş kaydedilemedi");
        return found;
    }
    private boolean discoverOfficialPage(URL page,String name,LinkedHashMap<String,String> found) throws Exception {
        HttpsURLConnection c=(HttpsURLConnection)page.openConnection();
        c.setInstanceFollowRedirects(false);c.setUseCaches(false);
        c.setConnectTimeout(3500);c.setReadTimeout(3500);
        try{
            if(c.getResponseCode()!=200)return false;
            String type=c.getContentType();if(type==null||!type.toLowerCase(Locale.ROOT).contains("text/html"))return false;
            String html;
            try(InputStream in=c.getInputStream()){html=new String(bounded(in,1024*1024),StandardCharsets.UTF_8);}
            // Only explicit public HTTPS HLS links on the broadcaster's own domain.
            java.util.regex.Matcher m=java.util.regex.Pattern.compile("https://[^\\s\"'<>]+?\\.m3u8(?=[\\s\"'<>]|$)",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(html);
            String host=page.getHost().toLowerCase(Locale.ROOT).replaceFirst("^www[.]", "");
            int count=0;
            while(m.find()&&count<5){
                URL u=new URL(m.group());String h=u.getHost().toLowerCase(Locale.ROOT);
                if(u.getUserInfo()!=null||host.isEmpty()||!(h.equals(host)||h.endsWith("."+host)))continue;
                found.putIfAbsent(u.toExternalForm(),name);count++;
            }
            return true;
        }finally{c.disconnect();}
    }
    private int dp(int value){return Math.round(value*getResources().getDisplayMetrics().density);}
    private void addFixedButton(LinearLayout parent,Button button){
        button.setTextSize(12); button.setMinHeight(0); button.setMinimumHeight(0);
        button.setPadding(dp(3),0,dp(3),0); button.setMaxLines(2);
        parent.addView(button,new LinearLayout.LayoutParams(-1,dp(34)));
    }
    private TextView addText(LinearLayout parent,String text,int size){TextView view=new TextView(this);view.setText(text);view.setTextSize(size);view.setTextColor(Color.WHITE);parent.addView(view);return view;}
}
