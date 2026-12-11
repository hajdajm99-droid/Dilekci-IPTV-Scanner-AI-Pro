package com.dilekci.scanner.ai.pro;

import android.app.Activity;
import android.os.Bundle;
import android.graphics.Color;
import android.widget.*;
import android.view.View;

public class MainActivity extends Activity {

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(32, 32, 32, 32);
        layout.setBackgroundColor(Color.rgb(15, 23, 42));

        TextView title = new TextView(this);
        title.setText("DİLEKÇİ IPTV SCANNER AI PRO");
        title.setTextSize(25);
        title.setTextColor(Color.WHITE);
        layout.addView(title);

        TextView version = new TextView(this);
        version.setText("V2 - Akıllı arama ekranı");
        version.setTextSize(18);
        version.setTextColor(Color.CYAN);
        layout.addView(version);

        EditText command = new EditText(this);
        command.setHint("Bana Almanya M3U listesi bul");
        command.setTextColor(Color.WHITE);
        command.setHintTextColor(Color.LTGRAY);
        command.setSingleLine(true);
        layout.addView(command);

        Button search = new Button(this);
        search.setText("BANA M3U BUL");
        layout.addView(search);

        TextView result = new TextView(this);
        result.setText("Komut bekleniyor...");
        result.setTextColor(Color.WHITE);
        result.setTextSize(18);
        layout.addView(result);

        search.setOnClickListener(v -> {
            String text = command.getText().toString().trim();

            if (text.isEmpty()) {
                text = "Bana dünyadan M3U listesi bul";
            }

            result.setText(
                "Alınan komut: " + text +
                "\n\nArama motoru henüz bağlı değil." +
                "\nYalnızca yasal ve izinli kaynaklar kullanılacak."
            );
        });

        ScrollView scroll = new ScrollView(this);
        scroll.addView(layout);
        setContentView(scroll);
        search.requestFocus();
    }
}