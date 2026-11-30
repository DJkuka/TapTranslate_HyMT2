package com.tap_to_translate.snap_translate.hymt2;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

/** Manager for user-imported TTF/OTF fonts. */
public final class FontManagerActivity extends Activity {
    private static final int REQUEST_IMPORT_FONTS = 7104;
    private LinearLayout fontList;

    public static void open(android.content.Context context) {
        if (context == null) return;
        Intent intent = new Intent(context, FontManagerActivity.class);
        if (!(context instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        context.startActivity(intent);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setTitle("Менеджер шрифтов");

        ScrollView scroll = new ScrollView(this);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        int side = dp(18);
        page.setPadding(side, dp(14), side, dp(20));
        scroll.addView(page);
        setContentView(scroll);

        TextView title = new TextView(this);
        title.setText("Пользовательские шрифты");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        page.addView(title);

        TextView description = new TextView(this);
        description.setText("Добавляйте TTF и OTF из памяти устройства или облачного хранилища. Шрифты сохраняются в приложении и доступны как в основном выборе шрифта по умолчанию, так и в редакторе отдельных панелей. Встроенные шрифты защищены от удаления.");
        description.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        description.setPadding(0, dp(8), 0, dp(12));
        page.addView(description);

        Button importButton = new Button(this);
        importButton.setText("Добавить шрифты");
        importButton.setAllCaps(false);
        importButton.setOnClickListener(v -> openDocumentPicker());
        page.addView(importButton);

        TextView note = new TextView(this);
        note.setText("Предпросмотр показывает латиницу и кириллицу. Если в самом файле нет русских букв, они могут отображаться пустыми или как отсутствующие символы. Другой шрифт автоматически не подставляется.");
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        note.setPadding(0, dp(10), 0, dp(12));
        page.addView(note);

        fontList = new LinearLayout(this);
        fontList.setOrientation(LinearLayout.VERTICAL);
        page.addView(fontList);
        refreshFontList();
    }

    private void openDocumentPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[] {
                "font/ttf", "font/otf", "application/x-font-ttf",
                "application/x-font-opentype", "application/octet-stream"
        });
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(intent, REQUEST_IMPORT_FONTS);
        } catch (Throwable error) {
            Toast.makeText(this, "Не удалось открыть выбор файлов", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_IMPORT_FONTS || resultCode != RESULT_OK || data == null) return;
        int imported = 0;
        int rejected = 0;
        ClipData clip = data.getClipData();
        if (clip != null && clip.getItemCount() > 0) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                if (importOne(clip.getItemAt(i).getUri())) imported++;
                else rejected++;
            }
        } else if (data.getData() != null) {
            if (importOne(data.getData())) imported++;
            else rejected++;
        }
        String message = imported > 0
                ? "Добавлено шрифтов: " + imported
                : "Подходящие шрифты не добавлены";
        if (rejected > 0) message += "; отклонено: " + rejected;
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        refreshFontList();
    }

    private boolean importOne(Uri uri) {
        try {
            PanelFontStore.importCustomFont(this, uri);
            return true;
        } catch (Throwable error) {
            String message = error.getMessage();
            Toast.makeText(this, message == null ? "Не удалось добавить файл шрифта" : message,
                    Toast.LENGTH_SHORT).show();
            return false;
        }
    }

    private void refreshFontList() {
        if (fontList == null) return;
        fontList.removeAllViews();
        List<PanelFontStore.CustomFont> fonts = PanelFontStore.listCustomFonts(this);
        if (fonts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("Пользовательских шрифтов пока нет.");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            empty.setPadding(0, dp(12), 0, dp(12));
            fontList.addView(empty);
            return;
        }
        for (PanelFontStore.CustomFont font : fonts) addFontRow(font);
    }

    private void addFontRow(PanelFontStore.CustomFont font) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.topMargin = dp(8);
        card.setBackgroundResource(android.R.drawable.dialog_holo_light_frame);
        fontList.addView(card, cardParams);

        TextView name = new TextView(this);
        name.setText(font.displayName);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        card.addView(name);

        Typeface typeface = PanelFontStore.loadCustomTypeface(this, font.fileName);
        TextView latin = new TextView(this);
        latin.setText("Aa Bb Cc 123");
        latin.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21);
        latin.setTypeface(typeface);
        card.addView(latin);

        TextView cyrillic = new TextView(this);
        cyrillic.setText("Аа Бб Вв Гг Дд Жж Яя");
        cyrillic.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        cyrillic.setTypeface(typeface);
        card.addView(cyrillic);

        TextView coverage = new TextView(this);
        coverage.setText(font.supportsCyrillic
                ? "Кириллица: основные русские буквы присутствуют"
                : "Внимание: основные русские буквы отсутствуют в шрифте");
        coverage.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        card.addView(coverage);

        Button delete = new Button(this);
        delete.setText("Удалить");
        delete.setAllCaps(false);
        delete.setOnClickListener(v -> confirmDelete(font));
        LinearLayout.LayoutParams deleteParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        deleteParams.gravity = Gravity.END;
        card.addView(delete, deleteParams);
    }

    private void confirmDelete(PanelFontStore.CustomFont font) {
        new AlertDialog.Builder(this)
                .setTitle("Удалить шрифт?")
                .setMessage("Файл «" + font.displayName + "» будет удалён из пользовательской библиотеки.")
                .setNegativeButton("Отмена", null)
                .setPositiveButton("Удалить", (dialog, which) -> {
                    boolean deleted = PanelFontStore.deleteCustomFont(this, font.fileName);
                    Toast.makeText(this, deleted ? "Шрифт удалён" : "Не удалось удалить шрифт",
                            Toast.LENGTH_SHORT).show();
                    refreshFontList();
                })
                .show();
    }

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value,
                getResources().getDisplayMetrics()));
    }
}
