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
    private VideoView preview;
    private TextView status;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final LinkedHashMap<String,String> queue = new LinkedHashMap<>();
    private int generation=0;
    private Uri exportUri;
    private String exportName;
    private final LinkedHashMap<String,String> successful = new LinkedHashMap<>();
    private void saveSuccessful(String url,String name) throws IOException {
        successful.put(url,name);
        StringBuilder text=new StringBuilder("#EXTM3U\n");
        for(Map.Entry<String,String> e:successful.entrySet()) text.append("#EXTINF:-1,").append(e.getValue().replace('\n',' ').replace('\r',' ')).append('\n').append(e.getKey()).append('\n');
        if(android.os.Build.VERSION.SDK_INT>=29){
            if(exportUri==null){
                android.content.ContentValues values=new android.content.ContentValues();
                values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,exportName);
                values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"audio/x-mpegurl");
                values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS);
                exportUri=getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
                if(exportUri==null)throw new IOException("Dosya oluşturulamadı");
            }
            try(OutputStream out=getContentResolver().openOutputStream(exportUri,"wt")){if(out==null)throw new IOException();out.write(text.toString().getBytes(StandardCharsets.UTF_8));}
        }else{try(FileOutputStream out=openFileOutput(exportName,MODE_PRIVATE)){out.write(text.toString().getBytes(StandardCharsets.UTF_8));}}
    }
    private byte[] bounded(InputStream in,int limit) throws IOException {
        ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] b=new byte[8192];int n;
        while((n=in.read(b))!=-1){if(out.size()+n>limit)throw new IOException("Boyut sınırı");out.write(b,0,n);}return out.toByteArray();
    }
    private void parseLocal(byte[] bytes,LinkedHashMap<String,String> found){
        String text=new String(bytes,StandardCharsets.UTF_8);String name="Kanal";
        if(text.contains("#EXT-X-"))return;
        for(String raw:text.split("\\r?\\n")){String line=raw.trim();if(line.startsWith("#EXTINF:")){int comma=line.indexOf(',');name=comma<0?"Kanal":line.substring(comma+1);}else if(line.startsWith("https://")){found.putIfAbsent(line,name);name="Kanal";}}
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32,32,32,32);
        layout.setBackgroundColor(Color.rgb(15,23,42));
        addText(layout,"DİLEKÇİ IPTV SCANNER AI PRO",25);
        addText(layout,"V7.2 - Xtream ve katalog arama",18);
        EditText command = new EditText(this);
        command.setSingleLine(true);
        command.setTextColor(Color.WHITE);
        command.setHintTextColor(Color.LTGRAY);
        command.setHint("Örnek: Kanada kanallarını bul");
        layout.addView(command);
        Button search = new Button(this);
        search.setText("DÜNYA KANALLARINI ARA");
        layout.addView(search);
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setTextColor(Color.WHITE);
        address.setHintTextColor(Color.LTGRAY);
        address.setHint("İzinli HTTPS M3U adresi");
        layout.addView(address);
        Button download = new Button(this);
        download.setText("M3U İNDİR VE LİSTELE");
        layout.addView(download);
        Button xtream = new Button(this); xtream.setText("XTREAM CODES (İZİNLİ HESAP)"); layout.addView(xtream);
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
        TextView result = addText(layout,"Yalnızca erişim izniniz olan listeleri kullanın.",18);
        search.setOnClickListener(v -> {
            String query = command.getText().toString().trim();
            search.setEnabled(false); download.setEnabled(false);
            result.setText("Güncel kanal kataloğu araştırılıyor...");
            new Thread(() -> {
                try {
                    String output = discover(query);
                    runOnUiThread(() -> { result.setText(output); search.setEnabled(true); download.setEnabled(true); });
                } catch(Exception e) {
                    runOnUiThread(() -> { result.setText("Katalog okunamadı. İnternet bağlantısını kontrol edin."); search.setEnabled(true); download.setEnabled(true); });
                }
            }).start();
        });
        download.setOnClickListener(v -> {
            String input = address.getText().toString().trim();
            download.setEnabled(false); search.setEnabled(false);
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
                                if(out.size()+n>5*1024*1024) throw new IOException("Liste 5 MB sınırını aşıyor.");
                                out.write(buffer,0,n);
                            }
                            bytes=out.toByteArray();
                        }
                    } finally { connection.disconnect(); }
                    String text=new String(bytes,StandardCharsets.UTF_8).replaceFirst("^\\uFEFF", "");
                    if(!text.trim().startsWith("#EXTM3U")) throw new IOException("Geçerli M3U başlığı bulunamadı.");
                    if(text.contains("#EXT-X-")) throw new IOException("Bu bir HLS yayın manifestosu; kanal listesi değil.");
                    LinkedHashMap<String,String> channels=new LinkedHashMap<>();
                    String name=null;
                    for(String raw:text.split("\\r?\\n")) {
                        String line=raw.trim();
                        if(line.startsWith("#EXTINF:")) { int comma=line.indexOf(','); name=comma>=0?line.substring(comma+1).trim():"Kanal"; }
                        else if(!line.isEmpty()&&!line.startsWith("#")) {
                            URL channel;
                            try { channel=new URL(url,line); } catch(Exception e){name=null;continue;}
                            if("https".equalsIgnoreCase(channel.getProtocol())||"http".equalsIgnoreCase(channel.getProtocol())) {
                                String key=channel.toExternalForm();
                                if(!channels.containsKey(key)) channels.put(key,name==null||name.isEmpty()?"Kanal":name);
                            }
                            name=null;
                        }
                    }
                    if(channels.isEmpty()) throw new IOException("Kanal adresi bulunamadı.");
                    try(FileOutputStream file=openFileOutput("indirilen_liste.m3u",MODE_PRIVATE)) { file.write(bytes); }
                    StringBuilder display=new StringBuilder("Bulunan benzersiz kanal: "+channels.size()+"\nListe uygulama içine kaydedildi.\nYayınlar henüz test edilmedi.\n\n");
                    int i=0;
                    for(String title:channels.values()) { display.append(++i).append(". ").append(title).append('\n'); }
                    runOnUiThread(()->{generation++; preview.stopPlayback(); queue.clear(); queue.putAll(channels); result.setText(display.toString());download.setEnabled(true);search.setEnabled(true);status.setText("Liste hazır: "+queue.size()+". Kalite testini başlatın.");});
                } catch(Exception e) { runOnUiThread(()->{result.setText("Liste indirilemedi veya okunamadı. HTTPS adresini ve liste biçimini kontrol edin.");download.setEnabled(true);search.setEnabled(true);}); }
            }).start();
        });
        Button local = new Button(this); local.setText("DOSYADAN YÜKLE (M3U / M3U8 / TXT / ZIP)"); layout.addView(local);
        local.setOnClickListener(v -> { Intent pick=new Intent(Intent.ACTION_OPEN_DOCUMENT); pick.setType("*/*"); pick.addCategory(Intent.CATEGORY_OPENABLE); startActivityForResult(pick,61); });
        Button scan=new Button(this); scan.setText("KALİTE TESTİNİ BAŞLAT"); layout.addView(scan);
        scan.setOnClickListener(v -> { if(queue.isEmpty()) {status.setText("Önce izinli liste yükleyin.");return;} generation++; successful.clear(); exportUri=null; exportName="DILEKCI_BASARILI_"+new java.text.SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())+".m3u"; test(new ArrayList<>(queue.keySet()),0,0,generation); });
        Button stop=new Button(this); stop.setText("TARAMAYI DURDUR"); layout.addView(stop); stop.setOnClickListener(v -> {generation++; preview.stopPlayback(); status.setText("Tarama durduruldu.");});
        ScrollView scroll=new ScrollView(this); scroll.addView(layout);
        LinearLayout root=new LinearLayout(this); root.setOrientation(LinearLayout.HORIZONTAL); root.setBackgroundColor(Color.rgb(15,23,42));
        root.addView(scroll,new LinearLayout.LayoutParams(0,-1, 4));
        LinearLayout right=new LinearLayout(this); right.setOrientation(LinearLayout.VERTICAL); right.setPadding(12,20,12,12);
        addText(right,"CANLI TV ÖNİZLEME",20); preview=new VideoView(this); right.addView(preview,new LinearLayout.LayoutParams(-1,0,1)); status=addText(right,"Tarama bekleniyor",18);
        root.addView(right,new LinearLayout.LayoutParams(0,-1,6)); setContentView(root); command.requestFocus();
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        if(request!=61 || result!=RESULT_OK || data==null || data.getData()==null) return;
        Uri uri=data.getData();
        new Thread(() -> { try(InputStream in=getContentResolver().openInputStream(uri); ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] bytes=bounded(in,16*1024*1024); LinkedHashMap<String,String> found=new LinkedHashMap<>();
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
            }else parseLocal(bytes,found);
            if(found.isEmpty())throw new IOException(); runOnUiThread(()->{generation++;preview.stopPlayback();queue.clear();queue.putAll(found);status.setText("Yüklenen: "+queue.size());});
        }catch(Exception e){runOnUiThread(()->status.setText("Dosya okunamadı. HTTPS M3U/TXT veya ZIP gerekli."));}}).start();
    }
    private void test(ArrayList<String> urls,int index,int passed,int token){
        if(token!=generation || isFinishing())return;
        if(index>=urls.size()){preview.stopPlayback();status.setText("Bitti. Başarılı: "+passed+" Başarısız: "+(index-passed));return;}
        String url=urls.get(index); String name=queue.get(url); final boolean[] done={false}; final boolean[] ready={false}; final boolean[] buffering={false}; final int[] last={-1}; final int[] ticks={0};
        status.setText("Test: "+name+" | "+(index+1)+"/"+urls.size()+" | Başarılı: "+passed+" | Başarısız: "+(index-passed));
        java.util.function.Consumer<Boolean> finish=ok->{if(done[0]||token!=generation)return;done[0]=true;boolean saved=ok; if(ok){try{saveSuccessful(url,name);}catch(Exception e){successful.remove(url);saved=false;}} preview.stopPlayback(); final int next=passed+(saved?1:0);timer.post(()->test(urls,index+1,next,token));};
        preview.setOnErrorListener((mp,w,e)->{finish.accept(false);return true;});
        preview.setOnCompletionListener(mp->finish.accept(false));
        preview.setOnInfoListener((mp,w,e)->{if(w==MediaPlayer.MEDIA_INFO_BUFFERING_START)buffering[0]=true;return false;});
        preview.setOnPreparedListener(mp->{if(done[0]||token!=generation)return;if(mp.getVideoHeight()<720){finish.accept(false);return;}ready[0]=true;preview.start();timer.postDelayed(new Runnable(){public void run(){if(done[0]||token!=generation)return;int p=preview.getCurrentPosition();if(buffering[0]||!preview.isPlaying()||(last[0]>=0&&p<=last[0])){finish.accept(false);return;}last[0]=p;if(++ticks[0]>=15)finish.accept(true);else timer.postDelayed(this,2000);}},2000);});
        try{preview.setVideoURI(Uri.parse(url));preview.start();timer.postDelayed(()->{if(!ready[0])finish.accept(false);},15000);}catch(Exception e){finish.accept(false);}
    }
    @Override protected void onStop(){generation++;timer.removeCallbacksAndMessages(null);if(preview!=null)preview.stopPlayback();super.onStop();}

    private String normalize(String value) {
        return Normalizer.normalize(value.toLowerCase(new Locale("tr","TR")), Normalizer.Form.NFD)
            .replaceAll("\\p{M}", "").replace('ı','i');
    }
    private JSONArray catalog(String name) throws Exception {
        URL url = new URL("https://iptv-org.github.io/api/" + name + ".json");
        HttpsURLConnection c = (HttpsURLConnection) url.openConnection();
        c.setConnectTimeout(15000); c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false);
        try {
            if(c.getResponseCode()!=200) throw new IOException("Katalog HTTP hatası");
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
    private String discover(String query) throws Exception {
        String q=normalize(query); String country="";
        int longest=0;
        for(String code:Locale.getISOCountries()) {
            Locale loc=new Locale("",code);
            for(String name:new String[]{loc.getDisplayCountry(new Locale("tr","TR")),loc.getDisplayCountry(Locale.ENGLISH)}) {
                String key=normalize(name);
                if(key.length()>longest && q.contains(key)) { country=code; longest=key.length(); }
            }
        }
        JSONArray channels=catalog("channels");
        String terms=q.replaceAll("\\b(bana|bul|ara|m3u|iptv|tv|kanal|kanallari|kanallarini|yerel|canli|dunya|tum|liste|listesi)\\b", " ").trim();
        StringBuilder result=new StringBuilder(); int count=0;
        for(int i=0;i<channels.length();i++) {
            JSONObject ch=channels.optJSONObject(i); if(ch==null || ch.optBoolean("is_nsfw",true)) continue;
            if(!ch.isNull("closed")) continue;
            String name=ch.optString("name"), website=ch.optString("website"), city=ch.optString("city");
            if(!country.isEmpty() && !country.equals(ch.optString("country"))) continue;
            if(country.isEmpty() && !terms.isEmpty() && !normalize(name+" "+city).contains(terms)) continue;
            if(!website.startsWith("https://")) continue;
            count++;
            result.append(count).append(". ").append(name).append(" — ").append(ch.optString("country")).append("\n").append(website).append("\n");
        }
        return "Bulunan katalog kaydı: "+count+"\nTüm eşleşen kayıtlar gösterilir. Bunlar yayıncı sitesi adaylarıdır; yayın izni ve M3U adresi doğrulanmadı.\n\n"+result;
    }
    private TextView addText(LinearLayout parent,String text,int size){TextView view=new TextView(this);view.setText(text);view.setTextSize(size);view.setTextColor(Color.WHITE);parent.addView(view);return view;}
}
