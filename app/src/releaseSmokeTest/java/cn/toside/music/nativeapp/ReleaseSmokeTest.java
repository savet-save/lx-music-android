package cn.toside.music.nativeapp;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Base64InputStream;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import java.util.function.Predicate;

import static org.junit.Assert.*;

/** Runs against the production keep rules using the framework and stable JNI entry points. */
public final class ReleaseSmokeTest extends Instrumentation {
    private static final int TEST_COUNT = 4;
    private Context context;
    private int current;
    private int failures;

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        start();
    }

    @Override public void onStart() {
        context = getTargetContext();
        runTest("quickJsEvaluatesScript", this::quickJsEvaluatesScript);
        runTest("mp3EncoderProducesAudio", this::mp3EncoderProducesAudio);
        runTest("mdxRunsOnnxInferenceAndReportsProgress", this::mdxRunsOnnxInferenceAndReportsProgress);
        runTest("metadataEditorPersistsAndReadsTagsAndCover", this::metadataEditorPersistsAndReadsTagsAndCover);
        Bundle result = new Bundle();
        result.putString("stream", failures == 0 ? "\nOK (" + TEST_COUNT + " tests)\n"
            : "\nTests run: " + TEST_COUNT + ", failures: " + failures + "\n");
        finish(Activity.RESULT_OK, result);
    }

    private void runTest(String name, TestCase test) {
        // Standard am instrument start, success and failure status codes.
        Bundle status = new Bundle();
        status.putString("id", ReleaseSmokeTest.class.getName());
        status.putString("class", ReleaseSmokeTest.class.getName());
        status.putString("test", name);
        status.putInt("numtests", TEST_COUNT);
        status.putInt("current", ++current);
        sendStatus(1, status);
        try {
            test.run();
            sendStatus(0, status);
        } catch (Throwable error) {
            failures++;
            status.putString("stack", android.util.Log.getStackTraceString(error));
            sendStatus(-2, status);
        }
    }

    private interface TestCase {
        void run() throws Exception;
    }

    private void quickJsEvaluatesScript() throws Exception {
        load("com.whl.quickjs.android.QuickJSLoader").getMethod("init").invoke(null);
        Class<?> js = load("com.whl.quickjs.wrapper.QuickJSContext");
        try (AutoCloseable runtime = (AutoCloseable) js.getMethod("create").invoke(null)) {
            assertEquals(42, ((Number) js.getMethod("evaluate", String.class).invoke(runtime, "21 * 2")).intValue());
        }
    }

    private void mp3EncoderProducesAudio() throws Exception {
        Class<?> encoder = load("cn.toside.music.nativeapp.data.Mp3Encoder");
        Object instance = encoder.getField("INSTANCE").get(null);
        long handle = (Long) encoder.getMethod("open", int.class, int.class).invoke(instance, 44100, 2);
        assertNotEquals(0L, handle);
        try {
            byte[] audio = (byte[]) encoder.getMethod("encode", long.class, short[].class, int.class)
                .invoke(instance, handle, new short[44100 * 2], 2);
            byte[] tail = (byte[]) encoder.getMethod("flush", long.class).invoke(instance, handle);
            assertTrue((audio != null && audio.length > 0) || (tail != null && tail.length > 0));
        } finally {
            encoder.getMethod("close", long.class).invoke(instance, handle);
        }
    }

    private void mdxRunsOnnxInferenceAndReportsProgress() throws Exception {
        File model = File.createTempFile("mdx-model", ".onnx", context.getCacheDir());
        File input = File.createTempFile("mdx-input", ".wav", context.getCacheDir());
        File output = File.createTempFile("mdx-output", ".wav", context.getCacheDir());
        int frames = 48000 * 7;
        try {
            try (InputStream asset = getContext().getAssets().open("mdx-identity.base64");
                 InputStream fixture = new Base64InputStream(asset, Base64.DEFAULT);
                 FileOutputStream file = new FileOutputStream(model)) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = fixture.read(buffer)) != -1) file.write(buffer, 0, count);
            }
            writeWave(input, frames);
            Class<?> bridge = load("cn.toside.music.nativeapp.karaoke.NativeMdx");
            Object instance = bridge.getField("INSTANCE").get(null);
            int[] last = new int[1];
            IntPredicate progress = value -> { last[0] = value; return true; };
            assertEquals(true, bridge.getMethod("separate", String.class, String.class, String.class, long.class,
                int.class, int.class, int.class, IntPredicate.class).invoke(instance, model.getPath(), input.getPath(),
                output.getPath(), (long) frames, 100, 200, 2, progress));
            assertEquals(100, last[0]);
            assertEquals(input.length(), output.length());
        } finally {
            model.delete();
            input.delete();
            output.delete();
        }
    }

    private void metadataEditorPersistsAndReadsTagsAndCover() throws Exception {
        File audio = File.createTempFile("release-tags", ".wav", context.getFilesDir());
        File cover = File.createTempFile("release-cover", ".png", context.getCacheDir());
        IntentFilter picker = new IntentFilter(Intent.ACTION_OPEN_DOCUMENT, "image/*");
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        ActivityMonitor monitor = addMonitor(picker,
            new Instrumentation.ActivityResult(Activity.RESULT_OK, new Intent().setData(Uri.fromFile(cover))), true);
        try {
            writeWave(audio, 48000);
            Bitmap picture = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            try (FileOutputStream file = new FileOutputStream(cover)) {
                assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, file));
            } finally {
                picture.recycle();
            }
            Intent intent = new Intent().setClassName(context, "cn.toside.music.nativeapp.ui.MetadataActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("id", 1L)
                .putExtra("uri", Uri.fromFile(audio).toString()).putExtra("title", "Original");
            Activity editor = startActivitySync(intent);
            try {
                EditText title = title(editor);
                Button save = button(editor, "metadata_save");
                await("metadata to load", save::isEnabled);
                runOnMainSync(() -> button(editor, "metadata_image_pick").performClick());
                String selected = editor.getString(resource("metadata_image_selected"));
                await("the cover to be selected", () -> find(editor.getWindow().getDecorView(), TextView.class,
                    view -> selected.contentEquals(view.getText())) != null);
                TextView status = find(editor.getWindow().getDecorView(), TextView.class,
                    view -> selected.contentEquals(view.getText()));
                assertNotNull(status);
                assertEquals("Original", title.getText().toString());
                runOnMainSync(() -> {
                    title.setText("Updated release tag");
                    save.performClick();
                });
                await("the metadata write to finish", () -> editor.isFinishing() || save.isEnabled());
                assertTrue("Could not save tags: " + status.getText(), editor.isFinishing());
            } finally {
                runOnMainSync(editor::finish);
            }
            Activity reopened = startActivitySync(intent);
            try {
                EditText title = title(reopened);
                String present = reopened.getString(resource("metadata_image_present"));
                await("saved tags and cover to load", () -> "Updated release tag".contentEquals(title.getText()) &&
                    find(reopened.getWindow().getDecorView(), TextView.class,
                        view -> present.contentEquals(view.getText())) != null);
            } finally {
                runOnMainSync(reopened::finish);
            }
        } finally {
            removeMonitor(monitor);
            audio.delete();
            cover.delete();
        }
    }

    private Button button(Activity editor, String name) {
        String text = editor.getString(resource(name));
        Button button = find(editor.getWindow().getDecorView(), Button.class, view -> text.contentEquals(view.getText()));
        assertNotNull(button);
        return button;
    }

    private int resource(String name) {
        int id = context.getResources().getIdentifier(name, "string", context.getPackageName());
        assertNotEquals("Missing resource " + name, 0, id);
        return id;
    }

    private EditText title(Activity editor) {
        EditText title = find(editor.getWindow().getDecorView(), EditText.class,
            field -> editor.getString(resource("metadata_title")).contentEquals(field.getContentDescription()));
        assertNotNull(title);
        return title;
    }

    private <T extends View> T find(View view, Class<T> type, Predicate<T> predicate) {
        if (type.isInstance(view) && predicate.test(type.cast(view))) return type.cast(view);
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                T match = find(group.getChildAt(i), type, predicate);
                if (match != null) return match;
            }
        }
        return null;
    }

    private void await(String operation, BooleanSupplier condition) {
        long deadline = SystemClock.elapsedRealtime() + 12000;
        boolean[] ready = new boolean[1];
        do {
            runOnMainSync(() -> ready[0] = condition.getAsBoolean());
            if (ready[0]) return;
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        fail("Timed out waiting for " + operation);
    }

    private Class<?> load(String name) throws ClassNotFoundException {
        return Class.forName(name, true, context.getClassLoader());
    }

    private static void writeWave(File file, int frames) throws Exception {
        int bytes = frames * 4;
        try (RandomAccessFile wav = new RandomAccessFile(file, "rw")) {
            wav.writeBytes("RIFF");
            wav.writeInt(Integer.reverseBytes(36 + bytes));
            wav.writeBytes("WAVEfmt ");
            wav.writeInt(Integer.reverseBytes(16));
            wav.writeShort(Short.reverseBytes((short) 1));
            wav.writeShort(Short.reverseBytes((short) 2));
            wav.writeInt(Integer.reverseBytes(48000));
            wav.writeInt(Integer.reverseBytes(48000 * 4));
            wav.writeShort(Short.reverseBytes((short) 4));
            wav.writeShort(Short.reverseBytes((short) 16));
            wav.writeBytes("data");
            wav.writeInt(Integer.reverseBytes(bytes));
            wav.write(new byte[bytes]);
        }
    }

}
