package com.dilekci.scanner.ai.pro;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import org.json.JSONObject;

/** Local, user-confirmed sharing of aggregate review counts only. */
public final class ReviewSummaryShareActivity extends Activity {
    private static final String CALLER = "com.dilekci.worldtv.premium";
    private static final String ACTION = "com.dilekci.scanner.ai.pro.READ_REVIEW_SUMMARY";
    private static final String EXTRA = "com.dilekci.scanner.ai.pro.REVIEW_SUMMARY_JSON";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_CANCELED);
        if (!CALLER.equals(getCallingPackage()) || !ACTION.equals(getIntent().getAction())) {
            finish();
            return;
        }

        final JSONObject summary;
        try {
            String report = getSharedPreferences("review_inventory_summary_v1", MODE_PRIVATE)
                    .getString("report", "");
            summary = makeSummary(report);
        } catch (Exception e) {
            new AlertDialog.Builder(this)
                    .setTitle("Ortak inceleme özeti")
                    .setMessage("Geçerli bir kayıtlı inceleme özeti bulunamadı.")
                    .setPositiveButton("Tamam", (d, w) -> finish())
                    .setOnCancelListener(d -> finish())
                    .show();
            return;
        }

        new AlertDialog.Builder(this)
                .setTitle("World TV ile özet paylaş")
                .setMessage("Toplam inceleme kaydı: " + summary.optInt("total")
                        + "\nYalnızca sayısal özet paylaşılacak. Kanal adresleri, hesap bilgileri ve kaynak ayarları paylaşılmaz.")
                .setNegativeButton("İptal", (d, w) -> finish())
                .setPositiveButton("Paylaş", (d, w) -> {
                    Intent result = new Intent();
                    result.putExtra(EXTRA, summary.toString());
                    setResult(RESULT_OK, result);
                    finish();
                })
                .setOnCancelListener(d -> finish())
                .show();
    }

    private static JSONObject makeSummary(String report) throws Exception {
        if (report == null || report.length() > 4096) throw new IllegalArgumentException("Özet");
        String[] lines = report.split("\n", 6);
        String[] labels = {"Toplam inceleme kaydı: ", "Nuvio Plugin: ", "Nuvio Addon: ",
                "CloudStream depo: ", "Tekrarlanan ad: "};
        if (lines.length != 6) throw new IllegalArgumentException("Özet");
        int[] values = new int[5];
        for (int i = 0; i < values.length; i++) {
            if (!lines[i].startsWith(labels[i])) throw new IllegalArgumentException("Özet");
            String digits = lines[i].substring(labels[i].length());
            if (!digits.matches("[0-9]{1,3}")) throw new IllegalArgumentException("Sayı");
            values[i] = Integer.parseInt(digits);
            if (values[i] > 250) throw new IllegalArgumentException("Sayı");
        }
        if (values[1] + values[2] + values[3] != values[0] || values[4] > values[0]) {
            throw new IllegalArgumentException("Sayı");
        }
        return new JSONObject()
                .put("schema", "dilekci.review.summary.v1")
                .put("total", values[0])
                .put("plugins", values[1])
                .put("addons", values[2])
                .put("repositories", values[3])
                .put("duplicates", values[4])
                .put("rights_verified", false)
                .put("content_verified", false);
    }
}
