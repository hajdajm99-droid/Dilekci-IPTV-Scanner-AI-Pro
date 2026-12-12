package com.dilekci.scanner.ai.pro;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Color;
import android.widget.*;
import java.net.URL;
import javax.net.ssl.HttpsURLConnection;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;

public class MainActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32,32,32,32);
        layout.setBackgroundColor(Color.rgb(15,23,42));
        addText(layout,"DİLEKÇİ IPTV SCANNER AI PRO",25);
        addText(layout,"V4 - M3U indirme ve liste okuma",18);
        EditText address = new EditText(this);
        address.setSingleLine(true);
        address.setTextColor(Color.WHITE);
        address.setHintTextColor(Color.LTGRAY);
        address.setHint("İzinli HTTPS M3U adresi");
        layout.addView(address);
        Button download = new Button(this);
        download.setText("M3U İNDİR VE LİSTELE");
        layout.addView(download);
        TextView result = addText(layout,"Yalnızca erişim izniniz olan listeleri kullanın.",18);
        download.setOnClickListener(v -> {
            String input = address.getText().toString().trim();
            download.setEnabled(false);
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
                    for(String title:channels.values()) { if(i>=200){display.append("\nİlk 200 kanal gösteriliyor.");break;} display.append(++i).append(". ").append(title).append('\n'); }
                    runOnUiThread(()->{result.setText(display.toString());download.setEnabled(true);});
                } catch(Exception e) { runOnUiThread(()->{result.setText("Liste indirilemedi veya okunamadı. HTTPS adresini ve liste biçimini kontrol edin.");download.setEnabled(true);}); }
            }).start();
        });
        ScrollView scroll=new ScrollView(this);
        scroll.addView(layout);setContentView(scroll);download.requestFocus();
    }
    private TextView addText(LinearLayout parent,String text,int size){TextView view=new TextView(this);view.setText(text);view.setTextSize(size);view.setTextColor(Color.WHITE);parent.addView(view);return view;}
}
