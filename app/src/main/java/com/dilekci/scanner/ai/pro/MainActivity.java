package com.dilekci.scanner.ai.pro;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Color;
import android.widget.*;
import android.content.Intent;
import android.net.Uri;
import java.text.Normalizer;
import java.util.Locale;

public class MainActivity extends Activity {
    // Official broadcaster pages only; not verified M3U endpoints.
    private static final String[][] SOURCES = {
        {"Almanya", "almanya|germany|alman", "Haber", "DW", "https://www.dw.com/"},
        {"Fransa", "fransa|france|fransiz", "Haber", "France 24", "https://www.france24.com/"},
        {"Türkiye", "turkiye|turkey|turk", "Haber", "TRT Haber", "https://www.trthaber.com/"},
        {"Japonya", "japonya|japan|japon", "Haber", "NHK World", "https://www3.nhk.or.jp/nhkworld/"},
        {"Kanada", "kanada|canada", "Belgesel", "Savoir Média", "https://savoir.media/"}
    };
    private static String normalize(String text) {
        return Normalizer.normalize(text.toLowerCase(new Locale("tr", "TR")), Normalizer.Form.NFD)
            .replaceAll("\\p{M}+", "").replace('ı', 'i');
    }
    private static boolean matches(String text, String aliases) {
        for (String alias : aliases.split("\\|")) {
            if (text.matches(".*\\b" + alias + "\\b.*")) return true;
        }
        return false;
    }
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = (int)(24 * getResources().getDisplayMetrics().density);
        layout.setPadding(pad, pad, pad, pad);
        layout.setBackgroundColor(Color.rgb(15,23,42));
        addText(layout, "DİLEKÇİ IPTV SCANNER AI PRO", 25, Color.WHITE);
        addText(layout, "V3 - Akıllı kaynak arama (kural tabanlı)", 18, Color.CYAN);
        EditText command = new EditText(this);
        command.setHint("Bana Almanya haber M3U listesi bul");
        command.setTextColor(Color.WHITE);
        command.setHintTextColor(Color.LTGRAY);
        command.setSingleLine(true);
        layout.addView(command);
        Button search = new Button(this);
        search.setText("KAYNAK BUL");
        layout.addView(search);
        TextView result = addText(layout, "Komut bekleniyor...", 18, Color.WHITE);
        LinearLayout results = new LinearLayout(this);
        results.setOrientation(LinearLayout.VERTICAL);
        layout.addView(results);
        search.setOnClickListener(v -> {
            results.removeAllViews();
            String query = normalize(command.getText().toString().trim());
            boolean world = query.isEmpty() || matches(query, "dunya|dunyadan|global|tum");
            String category = matches(query,"spor") ? "Spor" : matches(query,"belgesel") ? "Belgesel" : matches(query,"film|sinema") ? "Film" : matches(query,"dizi") ? "Dizi" : matches(query,"haber") ? "Haber" : "Tümü";
            int count = 0;
            for (String[] source : SOURCES) {
                if (!world && !matches(query, source[1])) continue;
                if (!category.equals("Tümü") && !category.equals(source[2])) continue;
                Button item = new Button(this);
                item.setText(source[0] + " - " + source[3] + " (resmi site)");
                item.setOnClickListener(b -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(source[4]))); }
                    catch (android.content.ActivityNotFoundException e) { Toast.makeText(this, "Tarayıcı bulunamadı.", Toast.LENGTH_LONG).show(); }
                });
                results.addView(item);
                count++;
            }
            result.setText("Kategori: " + category + "\nBulunan resmi kaynak: " + count + "\n" + (count == 0 ? "Almanya, Fransa, Türkiye, Japonya, Kanada veya dünya yazmayı deneyin.\n" : "") + "Bu sonuçlar resmi site bağlantılarıdır; M3U adresi veya çalışan yayın doğrulaması değildir.");
        });
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(layout);
        setContentView(scroll);
        search.requestFocus();
    }
    private TextView addText(LinearLayout parent, String text, int size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        parent.addView(view);
        return view;
    }
}
