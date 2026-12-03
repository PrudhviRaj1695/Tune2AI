package com.tune2ai.studio;

import android.content.Context;
import android.graphics.Bitmap;

import com.googlecode.tesseract.android.TessBaseAPI;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Reads text out of pictures (scanned PDF pages, photos of documents) with Tesseract, entirely on the phone: the
 * engine and its English language file ship inside the app and nothing is downloaded or sent anywhere.
 * ponytail: English only (decision D14). Another language is one more {@code <code>.traineddata} file in
 * assets/tessdata and its code in {@link #LANGUAGES}; accuracy on handwriting and on skewed phone photos is limited.
 * One engine instance is reused (creating it loads the language data), and calls are serialised.
 */
final class Ocr implements AutoCloseable {
    /** Result of reading one picture. */
    static final class Result {
        final String text;
        /** Tesseract's own mean confidence, 0 to 100. */
        final int confidence;

        Result(String text, int confidence) {
            this.text = text;
            this.confidence = confidence;
        }
    }

    static final String LANGUAGES = "eng";
    /** Pages (or photos) read with less confidence than this are reported as possibly misread. */
    static final int LOW_CONFIDENCE = 60;
    /** The long side, in pixels, a page is drawn at before reading: about 200 dpi for A4. */
    static final int TARGET_LONG_SIDE = 2200;

    private final Context context;
    private TessBaseAPI api;

    Ocr(Context context) {
        this.context = context.getApplicationContext();
    }

    /** Reads [bitmap] (ARGB_8888). Throws IOException when the engine cannot start. */
    synchronized Result read(Bitmap bitmap) throws IOException {
        if (api == null) {
            File dir = installLanguageData();
            TessBaseAPI engine = new TessBaseAPI();
            if (!engine.init(dir.getAbsolutePath(), LANGUAGES)) {
                engine.recycle();
                throw new IOException("text recognition could not start");
            }
            engine.setPageSegMode(TessBaseAPI.PageSegMode.PSM_AUTO);
            api = engine;
        }
        api.setImage(bitmap);
        String text = api.getUTF8Text();
        int confidence = api.meanConfidence();
        api.clear();
        return new Result(text == null ? "" : text.trim(), confidence);
    }

    /** Copies the language data out of the APK once (Tesseract reads it by file path). Returns the folder holding "tessdata". */
    private File installLanguageData() throws IOException {
        File root = new File(context.getFilesDir(), "ocr");
        File tessdata = new File(root, "tessdata");
        if (!tessdata.isDirectory() && !tessdata.mkdirs()) throw new IOException("could not create " + tessdata);
        for (String lang : LANGUAGES.split("\\+")) {
            File target = new File(tessdata, lang + ".traineddata");
            String asset = "tessdata/" + lang + ".traineddata";
            long size;
            try (android.content.res.AssetFileDescriptor fd = context.getAssets().openFd(asset)) {
                size = fd.getLength();
            } catch (IOException e) {
                throw new IOException("language data " + lang + " is missing from the app", e);
            }
            if (target.length() == size) continue; // already installed
            File part = new File(tessdata, lang + ".traineddata.part");
            try (InputStream in = context.getAssets().open(asset); OutputStream out = new FileOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            if (!part.renameTo(target)) throw new IOException("could not install " + lang + " language data");
        }
        return root;
    }

    /** Scale that draws a page of [w] x [h] points with its long side at [longSide] pixels. */
    static float scale(int w, int h, int longSide) {
        return longSide / (float) Math.max(1, Math.max(w, h));
    }

    /** Power-of-two decode factor that keeps a photo's long side at or above [longSide]. */
    static int sampleSize(int w, int h, int longSide) {
        int sample = 1;
        int side = Math.max(w, h);
        while (side / (sample * 2) >= longSide) sample *= 2;
        return sample;
    }

    @Override
    public synchronized void close() {
        if (api != null) {
            api.recycle();
            api = null;
        }
    }
}
