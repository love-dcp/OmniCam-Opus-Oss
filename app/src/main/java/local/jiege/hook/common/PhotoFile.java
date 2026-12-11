package local.jiege.hook.common;

import android.content.ContentResolver;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.provider.MediaStore;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Replaces a saved still without leaving a half-written JPEG behind and refreshes the media rows
 * that make a gallery show the old colour.
 *
 * <p>The camera keeps overwriting its own draft and this module may rewrite the same path again.
 * A direct truncate-and-write can therefore be interrupted by process death, storage pressure or a
 * concurrent camera write. The replacement is assembled in a hidden temporary file in the same
 * directory, flushed to disk, and renamed over the target. A rename also gives the gallery a new
 * file timestamp instead of leaving it on the inode that produced the red draft thumbnail.
 */
public final class PhotoFile {
    private static final String TAG = "PhotoFile";
    private static final AtomicLong SEQUENCE = new AtomicLong();

    private PhotoFile() {}

    /** Writes {@code bytes} to a temporary sibling and atomically replaces {@code photo}. */
    public static void replace(File photo, byte[] bytes) throws IOException {
        File directory = photo.getParentFile();
        if (directory == null || !directory.isDirectory()) {
            throw new IOException("photo directory is unavailable");
        }
        File temporary = new File(directory, "." + photo.getName() + ".omnicam-"
            + Long.toHexString(System.nanoTime()) + "-"
            + SEQUENCE.incrementAndGet() + ".tmp");
        try {
            try (FileOutputStream stream = new FileOutputStream(temporary)) {
                stream.write(bytes);
                stream.flush();
                stream.getFD().sync();
            }
            if (!temporary.setLastModified(System.currentTimeMillis())) {
                Log.i(TAG, "could not stamp " + temporary.getName());
            }
            move(temporary, photo);
            if (!photo.isFile() || photo.length() != bytes.length) {
                throw new IOException("replacement size mismatch for " + photo.getName());
            }
        } finally {
            if (temporary.exists() && !temporary.delete()) {
                Log.i(TAG, "could not remove temporary file " + temporary.getName());
            }
        }
    }

    private static void move(File source, File target) throws IOException {
        if (source.renameTo(target)) return;
        try {
            Files.move(source.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(source.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Re-scans the replaced path and drops the framework image thumbnail if Android still has one.
     * The scanner callback supplies the actual URI, avoiding a stale path query after the rename.
     */
    public static void refresh(Context context, File photo) {
        if (context == null || photo == null) return;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        final Context callbackContext = app;
        MediaScannerConnection.scanFile(callbackContext,
            new String[]{photo.getAbsolutePath()}, new String[]{"image/jpeg"},
            (path, uri) -> {
                if (uri == null) {
                    Log.i(TAG, "scanner did not return a media row for " + photo.getName());
                    return;
                }
                dropFrameworkThumbnail(callbackContext.getContentResolver(), uri);
                Log.i(TAG, "media row refreshed for " + photo.getName() + " as " + uri);
            });
    }

    private static void dropFrameworkThumbnail(ContentResolver resolver, Uri image) {
        long id = -1L;
        try (Cursor cursor = resolver.query(image, new String[]{MediaStore.MediaColumns._ID},
            null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) id = cursor.getLong(0);
        } catch (Throwable error) {
            Log.e(TAG, "image id lookup failed", error);
            return;
        }
        if (id < 0L) return;
        try {
            int removed = resolver.delete(
                Uri.parse("content://media/external/images/thumbnails"),
                "image_id=?", new String[]{Long.toString(id)});
            if (removed > 0) Log.i(TAG, "removed " + removed + " framework thumbnail row(s)");
        } catch (Throwable error) {
            // MediaProvider versions differ here; a scan is still the authoritative update.
            Log.i(TAG, "thumbnail cache not directly invalidatable: "
                + error.getClass().getSimpleName());
        }
    }
}
