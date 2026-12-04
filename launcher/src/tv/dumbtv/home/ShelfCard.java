package tv.dumbtv.home;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewOutlineProvider;

/**
 * One title on the Top Shelf, laid out like Apple TV's Continue Watching: a plain 16:9 picture
 * with nothing written on it but a thin progress bar, and, on the focused card only, the title's
 * name with the time left (or what it is) under the card. A pinned title has a small pin in the
 * top right. Focus lifts the card with a shadow, as on Apple TV, rather than drawing a ring. A
 * title without a picture gets a card in the app's colour with its name large.
 */
final class ShelfCard extends View {
    final Shelf.Entry entry;
    final int w, h, nameH;
    private final float radius;
    private final Paint art = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shade = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chip = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pin = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint detail = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint big = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint name = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final int color;
    private Bitmap bitmap;
    boolean pinned;

    /** Room under a card for the focused card's two lines. */
    static int nameHeight(Context c) {
        return Ui.dp(c, 44);
    }

    /** @param color the app's colour for a card without a picture */
    ShelfCard(Context c, Shelf.Entry entry, int w, int h, int color) {
        super(c);
        this.entry = entry;
        this.w = w;
        this.h = h;
        this.color = color;
        nameH = nameHeight(c);
        radius = Ui.dp(c, 12);
        setFocusable(true);
        setClickable(true);
        chip.setColor(0x99000000);
        pin.setColor(0xFFFFFFFF);
        detail.setColor(0xB3FFFFFF);
        detail.setTextSize(Ui.dp(c, 11));
        detail.setTypeface(Ui.MEDIUM);
        detail.setTextAlign(Paint.Align.CENTER);
        detail.setShadowLayer(Ui.dp(c, 5), 0, Ui.dp(c, 1), 0xB3000000);
        big.setColor(0xFFFFFFFF);
        big.setTextSize(Ui.dp(c, 22));
        big.setTypeface(Ui.SEMIBOLD);
        name.setTextSize(Ui.dp(c, 12));
        name.setTypeface(Ui.MEDIUM);
        name.setTextAlign(Paint.Align.CENTER);
        name.setShadowLayer(Ui.dp(c, 5), 0, Ui.dp(c, 1), 0xB3000000);
        // Only under the progress bar, so the bar reads on a bright picture.
        shade.setShader(new LinearGradient(0, h * 0.72f, 0, h,
                new int[] {0x00000000, 0x80000000}, null, Shader.TileMode.CLAMP));
        // The shadow follows the card, not the name under it.
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, ShelfCard.this.w, ShelfCard.this.h, radius);
            }
        });
    }

    void setBitmap(Bitmap b) {
        bitmap = b;
        if (b != null) {
            BitmapShader s = new BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            float scale = Math.max((float) w / b.getWidth(), (float) h / b.getHeight());
            Matrix m = new Matrix();
            m.setScale(scale, scale);
            m.postTranslate((w - b.getWidth() * scale) / 2f, (h - b.getHeight() * scale) / 2f);
            s.setLocalMatrix(m);
            art.setShader(s);
        }
        invalidate();
    }

    @Override
    protected void onMeasure(int ws, int hs) {
        setMeasuredDimension(w, h + nameH);
    }

    @Override
    protected void onFocusChanged(boolean focused, int direction, Rect previous) {
        super.onFocusChanged(focused, direction, previous);
        setPivotX(w / 2f);
        setPivotY(h / 2f);
        float s = focused ? 1.06f : 1f;
        animate().scaleX(s).scaleY(s).translationZ(focused ? Ui.dp(getContext(), 18) : 0)
                .setDuration(150).start();
        invalidate();
    }

    /**
     * The line under the focused card's name: "Today" or "Pinned" for a pin, else the episode
     * or channel and the time left ("S2 E4  ·  38 min left"), else the app's own status.
     */
    private String detailLine() {
        if (pinned) return entry.scheduled() ? "Today" : "Pinned";
        String sub = entry.subtitle == null ? "" : entry.subtitle;
        if (entry.duration > 0 && entry.progress > 0 && entry.progress < entry.duration) {
            long min = Math.max(1, (entry.duration - entry.progress + 30_000) / 60_000);
            String left = min >= 60 ? (min / 60) + " h " + (min % 60) + " min left" : min + " min left";
            return sub.isEmpty() ? left : sub + "  ·  " + left;
        }
        if (!sub.isEmpty()) return sub;
        return entry.status == null ? "" : entry.status;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float d = Ui.dp(getContext(), 1);
        box.set(0, 0, w, h);
        if (bitmap != null) {
            canvas.drawRoundRect(box, radius, radius, art);
        } else {
            fill.setShader(new LinearGradient(0, 0, w, h, new int[] {color, 0xFF101114},
                    null, Shader.TileMode.CLAMP));
            canvas.drawRoundRect(box, radius, radius, fill);
            // The title large, two lines at most, where a picture's logo would be.
            float maxW = w - 32 * d;
            String t = entry.title;
            CharSequence one = TextUtils.ellipsize(t, big, maxW, TextUtils.TruncateAt.END);
            canvas.drawText(one, 0, one.length(), 16 * d, h * 0.42f, big);
        }
        boolean progress = entry.duration > 0 && entry.progress > 0;
        if (progress) canvas.drawRoundRect(box, radius, radius, shade);

        if (pinned) {
            // A small pin in a dark round chip, top right: the shelf has no other word for it.
            float r = 13 * d, cx = w - 12 * d - r, cy = 12 * d + r;
            canvas.drawCircle(cx, cy, r, chip);
            canvas.drawCircle(cx, cy - 3.5f * d, 4.5f * d, pin);
            Path p = new Path();
            p.moveTo(cx - 3 * d, cy - 1 * d);
            p.lineTo(cx + 3 * d, cy - 1 * d);
            p.lineTo(cx, cy + 8 * d);
            p.close();
            canvas.drawPath(p, pin);
        }

        if (progress) {
            float pad = 16 * d, barY = h - 12 * d, bh = 3 * d, span = w - 2 * pad;
            float done = span * Math.min(1f, (float) entry.progress / entry.duration);
            bar.setColor(0x52FFFFFF);
            canvas.drawRoundRect(pad, barY, pad + span, barY + bh, bh, bh, bar);
            bar.setColor(0xFFFFFFFF);
            canvas.drawRoundRect(pad, barY, pad + done, barY + bh, bh, bh, bar);
        }

        // The name and what is left go under the focused card only, as on Apple TV.
        if (!isFocused()) return;
        name.setColor(0xFFFFFFFF);
        CharSequence n = TextUtils.ellipsize(entry.title, name, w - 8 * d, TextUtils.TruncateAt.END);
        float nameY = h + 22 * d;
        canvas.drawText(n, 0, n.length(), w / 2f, nameY, name);
        String det = detailLine();
        if (!det.isEmpty()) {
            CharSequence dl = TextUtils.ellipsize(det, detail, w - 8 * d, TextUtils.TruncateAt.END);
            canvas.drawText(dl, 0, dl.length(), w / 2f, nameY + 17 * d, detail);
        }
    }
}
