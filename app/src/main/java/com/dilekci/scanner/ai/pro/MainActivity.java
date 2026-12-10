package com.dilekci.scanner.ai.pro;
import android.app.Activity;
import android.os.Bundle;
import android.widget.*;
public class MainActivity extends Activity {
 @Override public void onCreate(Bundle state) { super.onCreate(state);
 LinearLayout layout = new LinearLayout(this); layout.setOrientation(LinearLayout.VERTICAL); layout.setPadding(48,48,48,48);
 TextView title = new TextView(this); title.setText("DİLEKÇİ IPTV SCANNER AI PRO"); title.setTextSize(26); layout.addView(title);
 TextView status = new TextView(this); status.setText("V1 — Başlangıç sürümü. Yapay zekâ ve tarama henüz bağlı değil."); status.setTextSize(18); layout.addView(status);
 Button info = new Button(this); info.setText("Proje durumu"); info.setOnClickListener(v -> new android.app.AlertDialog.Builder(this).setTitle("V1").setMessage("Bu sürüm yalnızca Android TV başlangıç ekranını test eder.").setPositiveButton("Tamam",null).show()); layout.addView(info); setContentView(layout); info.requestFocus(); }
}
