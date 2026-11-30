package com.tap_to_translate.snap_translate.hymt2;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.net.Uri;
import android.provider.OpenableColumns;
import android.text.TextPaint;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/** Per-panel typefaces and a persistent, app-private library of user fonts. */
public final class PanelFontStore {
    private static final String TAG = "TapTranslateFonts";
    private static final String CUSTOM_FONT_DIR = "custom_fonts";
    private static final long MAX_IMPORT_BYTES = 32L * 1024L * 1024L;

    private static final Map<Object, Typeface> FONT_OVERRIDES =
            Collections.synchronizedMap(new WeakHashMap<Object, Typeface>());
    private static final Map<String, Typeface> ASSET_TYPEFACES =
            Collections.synchronizedMap(new HashMap<String, Typeface>());
    private static final Map<String, Typeface> CUSTOM_TYPEFACES =
            Collections.synchronizedMap(new HashMap<String, Typeface>());
    private static final Map<TextPaint, FontState> FONT_STATES =
            Collections.synchronizedMap(new WeakHashMap<TextPaint, FontState>());

    private PanelFontStore() { }

    private static final class FontState {
        Typeface baseTypeface;
        Typeface lastAppliedOverride;
        FontState(Typeface base) { baseTypeface = base; }
    }

    public static final class CustomFont {
        public final String fileName;
        public final String displayName;
        public final boolean supportsCyrillic;

        CustomFont(String fileName, String displayName, boolean supportsCyrillic) {
            this.fileName = fileName;
            this.displayName = displayName;
            this.supportsCyrillic = supportsCyrillic;
        }
    }

    public static void setFont(Object region, Typeface typeface) {
        if (region == null) return;
        if (typeface == null) FONT_OVERRIDES.remove(region);
        else FONT_OVERRIDES.put(region, typeface);
    }

    /** Loads one of the original Tap Translate fonts bundled in assets/fonts. */
    public static Typeface loadTypeface(Context context, String assetPath) {
        if (context == null || assetPath == null || assetPath.length() == 0) {
            return Typeface.DEFAULT;
        }
        synchronized (ASSET_TYPEFACES) {
            Typeface cached = ASSET_TYPEFACES.get(assetPath);
            if (cached != null) return cached;
            try {
                Typeface loaded = Typeface.createFromAsset(context.getAssets(), "fonts/" + assetPath);
                ASSET_TYPEFACES.put(assetPath, loaded);
                return loaded;
            } catch (Throwable error) {
                Log.e(TAG, "Could not load bundled font " + assetPath, error);
                return Typeface.DEFAULT;
            }
        }
    }

    /** Loads a font from the persistent user library. */
    public static Typeface loadCustomTypeface(Context context, String fileName) {
        if (context == null || !isSafeFontFileName(fileName)) return Typeface.DEFAULT;
        synchronized (CUSTOM_TYPEFACES) {
            Typeface cached = CUSTOM_TYPEFACES.get(fileName);
            if (cached != null) return cached;
            try {
                File directory = customFontDirectory(context).getCanonicalFile();
                File file = new File(directory, fileName).getCanonicalFile();
                if (!directory.equals(file.getParentFile()) || !file.isFile()) {
                    return Typeface.DEFAULT;
                }
                Typeface loaded = Typeface.createFromFile(file);
                CUSTOM_TYPEFACES.put(fileName, loaded);
                return loaded;
            } catch (Throwable error) {
                Log.e(TAG, "Could not load user font " + fileName, error);
                return Typeface.DEFAULT;
            }
        }
    }

    /**
     * The host renderer passes an already case-adjusted display string. Resolve
     * the model's original text and apply the exact same HAWK_UPCASE preference
     * for the custom Canvas path, so custom fonts react to the toggle as well.
     */
    public static CharSequence resolvePanelText(Object region, CharSequence rendererText) {
        if (region == null) return rendererText;
        String original = rendererText == null ? "" : rendererText.toString();
        try {
            Field textField = region.getClass().getDeclaredField("b");
            textField.setAccessible(true);
            Object value = textField.get(region);
            if (value instanceof String) original = (String) value;
        } catch (Throwable error) {
            Log.w(TAG, "Could not read original panel text; using renderer text", error);
            return rendererText;
        }

        try {
            Class<?> gate = Class.forName("ca.d2");
            Method gateMethod = gate.getDeclaredMethod("d");
            gateMethod.setAccessible(true);
            Object enabled = gateMethod.invoke(null);
            if (!Boolean.TRUE.equals(enabled)) return original;

            Class<?> settings = Class.forName("qh.n");
            Method readPreference = settings.getDeclaredMethod("a", Object.class, String.class);
            readPreference.setAccessible(true);
            Object setting = readPreference.invoke(null, Boolean.TRUE, "HAWK_UPCASE");
            return Boolean.TRUE.equals(setting) ? original.toUpperCase() : original;
        } catch (Throwable error) {
            Log.w(TAG, "Could not read HAWK_UPCASE; using the host's display text", error);
            return rendererText;
        }
    }

    /** Returns a sorted snapshot of fonts imported by the user. */
    public static List<CustomFont> listCustomFonts(Context context) {
        ArrayList<CustomFont> result = new ArrayList<CustomFont>();
        if (context == null) return result;
        File[] files = customFontDirectory(context).listFiles();
        if (files == null) return result;
        for (File file : files) {
            if (file == null || !file.isFile() || !isSafeFontFileName(file.getName())) continue;
            Typeface typeface = loadCustomTypeface(context, file.getName());
            result.add(new CustomFont(file.getName(), displayName(file.getName()),
                    hasCyrillicSupport(typeface)));
        }
        Collections.sort(result, new Comparator<CustomFont>() {
            @Override public int compare(CustomFont left, CustomFont right) {
                return left.displayName.compareToIgnoreCase(right.displayName);
            }
        });
        return result;
    }

    /** Adds user fonts to the host-wide HAWK_FONT_FULL selector. */
    public static void appendCustomFontIds(Context context, List<String> fontIds) {
        if (context == null || fontIds == null) return;
        for (CustomFont font : listCustomFonts(context)) {
            String id = "custom:" + font.fileName;
            if (!fontIds.contains(id)) fontIds.add(id);
        }
    }

    /** Imports and validates a TTF/OTF file into app-private storage. */
    public static String importCustomFont(Context context, Uri uri) throws Exception {
        if (context == null || uri == null) {
            throw new IllegalArgumentException("Файл шрифта не выбран");
        }
        String sourceName = queryDisplayName(context.getContentResolver(), uri);
        if (sourceName == null || sourceName.trim().length() == 0) {
            sourceName = "CustomFont.ttf";
        }
        String lower = sourceName.toLowerCase(Locale.ROOT);
        String extension;
        if (lower.endsWith(".ttf")) extension = ".ttf";
        else if (lower.endsWith(".otf")) extension = ".otf";
        else throw new IllegalArgumentException("Поддерживаются только файлы TTF и OTF");

        File directory = customFontDirectory(context);
        File temporary = File.createTempFile("font_import_", ".tmp", directory);
        boolean committed = false;
        try {
            InputStream input = context.getContentResolver().openInputStream(uri);
            if (input == null) {
                throw new IllegalArgumentException("Не удалось открыть выбранный файл");
            }
            long copied = 0L;
            try (InputStream in = input; FileOutputStream out = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    copied += count;
                    if (copied > MAX_IMPORT_BYTES) {
                        throw new IllegalArgumentException("Размер шрифта превышает 32 МБ");
                    }
                    out.write(buffer, 0, count);
                }
                out.getFD().sync();
            }
            if (copied < 128L) {
                throw new IllegalArgumentException("Файл слишком мал или пуст");
            }

            // Reject damaged or non-font files before adding them to the library.
            Typeface.createFromFile(temporary);
            String baseName = sourceName.substring(0, sourceName.length() - extension.length());
            StringBuilder safeName = new StringBuilder();
            for (int i = 0; i < baseName.length(); i++) {
                char ch = baseName.charAt(i);
                safeName.append(Character.isLetterOrDigit(ch) || ch == '.' || ch == '_' || ch == '-'
                        ? ch : '_');
            }
            if (safeName.length() == 0) safeName.append("CustomFont");

            String outputName = uniqueFileName(directory, safeName.toString(), extension);
            File target = new File(directory, outputName);
            if (!temporary.renameTo(target)) {
                try (InputStream in = new java.io.FileInputStream(temporary);
                     FileOutputStream out = new FileOutputStream(target)) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = in.read(buffer)) != -1) out.write(buffer, 0, count);
                    out.getFD().sync();
                }
                if (!temporary.delete()) Log.w(TAG, "Could not remove temporary font copy");
            }
            committed = true;
            synchronized (CUSTOM_TYPEFACES) { CUSTOM_TYPEFACES.remove(outputName); }
            Log.i(TAG, "Imported user font " + outputName + " (" + copied + " bytes)");
            return outputName;
        } finally {
            if (!committed && temporary.exists() && !temporary.delete()) {
                Log.w(TAG, "Could not clean temporary font import");
            }
        }
    }

    public static boolean deleteCustomFont(Context context, String fileName) {
        if (context == null || !isSafeFontFileName(fileName)) return false;
        try {
            File directory = customFontDirectory(context).getCanonicalFile();
            File file = new File(directory, fileName).getCanonicalFile();
            if (!directory.equals(file.getParentFile()) || !file.isFile()) return false;
            boolean deleted = file.delete();
            if (deleted) {
                // Existing overlays may finish their current session with the in-memory face.
                synchronized (CUSTOM_TYPEFACES) { CUSTOM_TYPEFACES.remove(fileName); }
                Log.i(TAG, "Deleted user font " + fileName);
            }
            return deleted;
        } catch (Throwable error) {
            Log.e(TAG, "Could not delete user font " + fileName, error);
            return false;
        }
    }

    private static boolean hasCyrillicSupport(Typeface typeface) {
        Paint paint = new Paint();
        paint.setTypeface(typeface == null ? Typeface.DEFAULT : typeface);
        return paint.hasGlyph("Ж") && paint.hasGlyph("ж")
                && paint.hasGlyph("Я") && paint.hasGlyph("я")
                && paint.hasGlyph("Ё") && paint.hasGlyph("ё");
    }

    private static File customFontDirectory(Context context) {
        File directory = new File(context.getFilesDir(), CUSTOM_FONT_DIR);
        if (!directory.exists() && !directory.mkdirs()) {
            Log.e(TAG, "Could not create user font directory " + directory);
        }
        return directory;
    }

    private static String queryDisplayName(ContentResolver resolver, Uri uri) {
        Cursor cursor = null;
        try {
            cursor = resolver.query(uri, new String[] {OpenableColumns.DISPLAY_NAME},
                    null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) return cursor.getString(index);
            }
        } catch (Throwable error) {
            Log.w(TAG, "Could not read font filename from document provider", error);
        } finally {
            if (cursor != null) cursor.close();
        }
        return null;
    }

    private static String uniqueFileName(File directory, String baseName, String extension) {
        String candidate = baseName + extension;
        int suffix = 2;
        while (new File(directory, candidate).exists()) {
            candidate = baseName + "_" + suffix++ + extension;
        }
        return candidate;
    }

    private static String displayName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String name = dot > 0 ? fileName.substring(0, dot) : fileName;
        return name.replace('_', ' ');
    }

    private static boolean isSafeFontFileName(String fileName) {
        if (fileName == null || fileName.length() == 0
                || fileName.indexOf('/') >= 0 || fileName.indexOf('\\') >= 0
                || fileName.equals(".") || fileName.equals("..")) return false;
        String lower = fileName.toLowerCase(Locale.ROOT);
        return lower.endsWith(".ttf") || lower.endsWith(".otf");
    }

    /**
     * Apply a per-panel override without freezing the global font. If the host
     * changes TextPaint while this renderer is active, that new typeface becomes
     * the baseline; panels without overrides restore that current baseline.
     */
    public static void apply(TextPaint paint, Object region) {
        if (paint == null) return;
        synchronized (FONT_STATES) {
            Typeface current = paint.getTypeface();
            FontState state = FONT_STATES.get(paint);
            if (state == null) {
                state = new FontState(current);
                FONT_STATES.put(paint, state);
            } else if (state.lastAppliedOverride == null
                    || current != state.lastAppliedOverride) {
                state.baseTypeface = current;
            }

            Typeface override = region == null ? null : FONT_OVERRIDES.get(region);
            if (override != null) {
                if (current != override) paint.setTypeface(override);
                state.lastAppliedOverride = override;
            } else {
                Typeface base = state.baseTypeface;
                if (current != base) paint.setTypeface(base);
                state.lastAppliedOverride = null;
            }
        }
    }
}
