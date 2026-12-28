package tw.nekomimi.nekogram.summary;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/** The pictures of messages as small JPEG files, for a question to a model. UI thread. */
final class PictureLoader implements NotificationCenter.NotificationCenterDelegate {

    enum Kind {PHOTO, STICKER, VIDEO, PREVIEW}

    /**
     * @param file the name of it, a failure is told by it
     * @param size as in the chat itself: with another one it is loaded again and to another folder
     */
    record Picture(MessageObject message, ImageLocation location, Kind kind, String file, long size) {
    }

    // the network can be slow or gone: the question goes on without the picture
    private static final int TIMEOUT_MS = 30 * 1000;
    private static final int MAX_SIDE = 1280;
    private static final long MAX_FILE_BYTES = 15 * 1024 * 1024;
    // a big one would not get through to the process of the model
    private static final int MAX_BYTES = 200 * 1024;
    private static final Set<String> TYPES = Set.of("image/jpeg", "image/jpg", "image/png", "image/webp", "image/heic", "image/heif", "image/bmp");

    private final int account;
    private final List<Picture> pictures;
    private final int side;
    private final Consumer<List<byte[]>> onDone;
    private final ArrayList<ImageReceiver> receivers = new ArrayList<>();
    private final Runnable timeout = this::finish;
    private final byte[][] results;
    private final boolean[] done;
    private int left;
    private boolean finished;

    /** The picture of a message, null if there is none, or if it may be looked at only once. */
    static Picture find(MessageObject message) {
        var media = message == null || message.messageOwner == null ? null : MessageObject.getMedia(message.messageOwner);
        if (media == null || media.ttl_seconds != 0) {
            return null;
        }
        if (media instanceof TLRPC.TL_messageMediaPhoto) {
            return find(message, media.photo, Kind.PHOTO);
        }
        if (media instanceof TLRPC.TL_messageMediaWebPage && media.webpage != null) {
            return find(message, media.webpage.photo, Kind.PREVIEW);
        }
        var document = media instanceof TLRPC.TL_messageMediaDocument ? media.document : null;
        if (document == null || message.isVoice() || message.isRoundVideo() || message.isMusic()) {
            return null;
        }
        var kind = message.isAnyKindOfSticker() ? Kind.STICKER : message.isVideo() || message.isGif() ? Kind.VIDEO : Kind.PHOTO;
        if (kind != Kind.VIDEO && !message.isAnimatedSticker() && !message.isVideoSticker() && document.mime_type != null && TYPES.contains(document.mime_type.toLowerCase()) && document.size <= MAX_FILE_BYTES) {
            return new Picture(message, ImageLocation.getForDocument(document), kind, FileLoader.getAttachFileName(document), 0);
        }
        // a file that is not a picture has a preview too, of its first page
        var frame = FileLoader.getClosestPhotoSizeWithSize(document.thumbs, MAX_SIDE, false, null, true);
        return frame == null ? null : new Picture(message, ImageLocation.getForDocument(frame, document), kind == Kind.PHOTO ? Kind.PREVIEW : kind, FileLoader.getAttachFileName(frame), 0);
    }

    private static Picture find(MessageObject message, TLRPC.Photo photo, Kind kind) {
        var size = photo == null ? null : FileLoader.getClosestPhotoSizeWithSize(photo.sizes, MAX_SIDE, false, null, true);
        return size == null ? null : new Picture(message, ImageLocation.getForPhoto(size, photo), kind, FileLoader.getAttachFileName(size), kind == Kind.PHOTO ? size.size : 0);
    }

    /** @param onDone gets a file for each of the pictures, null for one that has not been loaded */
    PictureLoader(int account, List<Picture> pictures, int side, Consumer<List<byte[]>> onDone) {
        this.account = account;
        this.pictures = pictures;
        this.side = side;
        this.onDone = onDone;
        results = new byte[pictures.size()][];
        done = new boolean[results.length];
        left = results.length;
        AndroidUtilities.runOnUIThread(timeout, TIMEOUT_MS);
        NotificationCenter.getInstance(account).addObserver(this, NotificationCenter.fileLoadFailed);
        for (int i = 0; i < results.length; i++) {
            load(pictures.get(i), i);
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        for (int i = 0; i < results.length && !finished; i++) {
            if (pictures.get(i).file.equals(args[0])) {
                setDone(i, null);
            }
        }
    }

    private void setDone(int index, byte[] file) {
        if (finished || done[index]) {
            return;
        }
        done[index] = true;
        results[index] = file;
        if (--left == 0) {
            finish();
        }
    }

    void cancel() {
        finished = true;
        AndroidUtilities.cancelRunOnUIThread(timeout);
        NotificationCenter.getInstance(account).removeObserver(this, NotificationCenter.fileLoadFailed);
        for (var receiver : receivers) {
            receiver.clearImage();
        }
        receivers.clear();
    }

    private void finish() {
        if (!finished) {
            cancel();
            var list = new ArrayList<byte[]>();
            for (var result : results) {
                list.add(result);
            }
            onDone.accept(list);
        }
    }

    private void load(Picture picture, int index) {
        var receiver = new ImageReceiver();
        receivers.add(receiver);
        receiver.setCurrentAccount(account);
        receiver.setDelegate((view, set, thumb, memCache) -> {
            if (!set || thumb || finished || done[index]) {
                return;
            }
            var holder = view.getBitmapSafe();
            if (holder == null || holder.bitmap == null || holder.bitmap.isRecycled()) {
                return;
            }
            // the delegate can be called again for the same picture
            view.setDelegate(null);
            int orientation = view.getOrientation();
            int invert = view.getInvert();
            Utilities.globalQueue.postRunnable(() -> {
                var file = compress(holder.bitmap, side, orientation, invert);
                AndroidUtilities.runOnUIThread(() -> {
                    holder.release();
                    setDone(index, file);
                });
            });
        });
        // the filter counts in density-independent pixels
        String filter = Math.max(1, Math.round(MAX_SIDE / AndroidUtilities.density)) + "_" + Math.max(1, Math.round(MAX_SIDE / AndroidUtilities.density));
        receiver.setImage(picture.location, filter, null, null, picture.size, picture.kind == Kind.STICKER ? "webp" : null, picture.message, picture.message.shouldEncryptPhotoOrVideo() ? 2 : 0);
    }

    /** @param orientation and invert, how {@link ImageReceiver} turns the bitmap when it draws it */
    private static byte[] compress(Bitmap bitmap, int side, int orientation, int invert) {
        try {
            float scale = Math.min(1f, (float) side / Math.max(bitmap.getWidth(), bitmap.getHeight()));
            boolean lies = orientation % 180 != 0;
            int width = Math.max(1, Math.round((lies ? bitmap.getHeight() : bitmap.getWidth()) * scale));
            int height = Math.max(1, Math.round((lies ? bitmap.getWidth() : bitmap.getHeight()) * scale));
            var scaled = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            var canvas = new Canvas(scaled);
            // a sticker is transparent
            canvas.drawColor(Color.WHITE);
            canvas.scale(invert == 1 ? -1 : 1, invert == 2 ? -1 : 1, width / 2f, height / 2f);
            canvas.translate(width / 2f, height / 2f);
            canvas.rotate(orientation);
            float halfWidth = (lies ? height : width) / 2f;
            float halfHeight = (lies ? width : height) / 2f;
            canvas.drawBitmap(bitmap, null, new RectF(-halfWidth, -halfHeight, halfWidth, halfHeight), new Paint(Paint.FILTER_BITMAP_FLAG));
            var stream = new ByteArrayOutputStream();
            for (int quality = 85; quality >= 40; quality -= 15) {
                stream.reset();
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, stream);
                if (stream.size() <= MAX_BYTES || side > 1000) {
                    break;
                }
            }
            scaled.recycle();
            return stream.toByteArray();
        } catch (Throwable e) {
            FileLog.e(e);
            return null;
        }
    }
}
