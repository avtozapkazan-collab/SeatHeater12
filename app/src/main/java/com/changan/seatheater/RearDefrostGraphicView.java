package com.changan.seatheater;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;

/**
 * Наглядная схема заднего стекла с горизонтальными нитями обогрева
 * и двух боковых зеркал.
 *
 * Выключен (0x13400504, area=2, value=0): нити и контуры зеркал серые.
 * Включён (0x13400504, area=2, value=1): нити и элементы зеркал горят красным с мягким свечением.
 */
public class RearDefrostGraphicView extends View {

    private boolean heatingActive = false;

    private final Paint cardBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint cardBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mirrorFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint mirrorStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint armPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lineGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lineCorePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path glassPath = new Path();
    private final Path leftMirrorPath = new Path();
    private final Path rightMirrorPath = new Path();
    private final Path elementPath = new Path();
    private final RectF cardRect = new RectF();
    private final RectF badgeRect = new RectF();

    public RearDefrostGraphicView(Context context) {
        super(context);
        init();
    }

    public RearDefrostGraphicView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public RearDefrostGraphicView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        float density = getResources().getDisplayMetrics().density;

        cardBgPaint.setStyle(Paint.Style.FILL);
        cardBgPaint.setColor(0xFF151922);

        cardBorderPaint.setStyle(Paint.Style.STROKE);
        cardBorderPaint.setStrokeWidth(1.5f * density);
        cardBorderPaint.setColor(0xFF282E3B);

        glassFillPaint.setStyle(Paint.Style.FILL);
        glassStrokePaint.setStyle(Paint.Style.STROKE);
        glassStrokePaint.setStrokeWidth(2.2f * density);
        glassStrokePaint.setStrokeJoin(Paint.Join.ROUND);

        mirrorFillPaint.setStyle(Paint.Style.FILL);
        mirrorStrokePaint.setStyle(Paint.Style.STROKE);
        mirrorStrokePaint.setStrokeWidth(2.0f * density);
        mirrorStrokePaint.setStrokeJoin(Paint.Join.ROUND);

        armPaint.setStyle(Paint.Style.STROKE);
        armPaint.setStrokeWidth(5.5f * density);
        armPaint.setStrokeCap(Paint.Cap.ROUND);
        armPaint.setColor(0xFF394152);

        lineGlowPaint.setStyle(Paint.Style.STROKE);
        lineGlowPaint.setStrokeWidth(8.0f * density);
        lineGlowPaint.setStrokeCap(Paint.Cap.ROUND);
        lineGlowPaint.setStrokeJoin(Paint.Join.ROUND);

        lineCorePaint.setStyle(Paint.Style.STROKE);
        lineCorePaint.setStrokeWidth(2.8f * density);
        lineCorePaint.setStrokeCap(Paint.Cap.ROUND);
        lineCorePaint.setStrokeJoin(Paint.Join.ROUND);

        labelPaint.setTextAlign(Paint.Align.CENTER);
        labelPaint.setTextSize(11.5f * density);
        labelPaint.setColor(0xFF8C93A2);

        badgeFillPaint.setStyle(Paint.Style.FILL);
        badgeTextPaint.setTextAlign(Paint.Align.CENTER);
        badgeTextPaint.setTextSize(11f * density);
        badgeTextPaint.setFakeBoldText(true);
    }

    public void setHeatingActive(boolean active) {
        if (this.heatingActive != active) {
            this.heatingActive = active;
            invalidate();
        }
    }

    public boolean isHeatingActive() {
        return heatingActive;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float d = getResources().getDisplayMetrics().density;

        // Фон карточки схемы
        float pad = 2f * d;
        cardRect.set(pad, pad, w - pad, h - pad);
        float corner = 16f * d;
        canvas.drawRoundRect(cardRect, corner, corner, cardBgPaint);
        cardBorderPaint.setColor(heatingActive ? 0x66FF3B30 : 0xFF282E3B);
        canvas.drawRoundRect(cardRect, corner, corner, cardBorderPaint);

        // Цвета состояний
        if (heatingActive) {
            glassFillPaint.setColor(0xFF2A1416);
            glassStrokePaint.setColor(0xFFFF5247);
            mirrorFillPaint.setColor(0xFF2A1416);
            mirrorStrokePaint.setColor(0xFFFF5247);
            lineGlowPaint.setColor(0x55FF3B30);
            lineCorePaint.setColor(0xFFFF3B30);
            labelPaint.setColor(0xFFFF8A80);
            badgeFillPaint.setColor(0x33FF3B30);
            badgeTextPaint.setColor(0xFFFF6961);
        } else {
            glassFillPaint.setColor(0xFF1B202C);
            glassStrokePaint.setColor(0xFF4F5768);
            mirrorFillPaint.setColor(0xFF1B202C);
            mirrorStrokePaint.setColor(0xFF4F5768);
            lineGlowPaint.setColor(0x00000000);
            lineCorePaint.setColor(0xFF646B7A);
            labelPaint.setColor(0xFF8C93A2);
            badgeFillPaint.setColor(0xFF232836);
            badgeTextPaint.setColor(0xFF8C93A2);
        }

        float cx = w * 0.5f;
        float topY = h * 0.16f;
        float botY = h * 0.72f;
        float glassH = botY - topY;

        // Адаптивные размеры стекла и зеркал
        float glassBotHalf = Math.min(w * 0.28f, 155f * d);
        float glassTopHalf = glassBotHalf * 0.80f;
        float mirrorGap = Math.max(16f * d, w * 0.03f);
        float mirrorW = Math.min(w * 0.135f, 76f * d);
        float mirrorH = glassH * 0.50f;
        float mirrorMidY = topY + glassH * 0.54f;

        // Левое боковое зеркало (трапеция со скруглением)
        float lmRight = cx - glassBotHalf - mirrorGap;
        float lmLeft = lmRight - mirrorW;
        float lmTop = mirrorMidY - mirrorH * 0.5f;
        float lmBot = mirrorMidY + mirrorH * 0.5f;
        canvas.drawLine(lmRight - 2f * d, mirrorMidY + mirrorH * 0.18f, cx - glassBotHalf + 2f * d, mirrorMidY + mirrorH * 0.30f, armPaint);

        leftMirrorPath.reset();
        leftMirrorPath.moveTo(lmLeft + mirrorW * 0.28f, lmTop);
        leftMirrorPath.lineTo(lmRight, lmTop + mirrorH * 0.08f);
        leftMirrorPath.quadTo(lmRight + 3f * d, mirrorMidY, lmRight, lmBot);
        leftMirrorPath.lineTo(lmLeft + mirrorW * 0.16f, lmBot);
        leftMirrorPath.quadTo(lmLeft - 2f * d, lmBot - mirrorH * 0.04f, lmLeft, lmBot - mirrorH * 0.28f);
        leftMirrorPath.lineTo(lmLeft + mirrorW * 0.05f, lmTop + mirrorH * 0.22f);
        leftMirrorPath.quadTo(lmLeft + mirrorW * 0.10f, lmTop, lmLeft + mirrorW * 0.28f, lmTop);
        leftMirrorPath.close();
        canvas.drawPath(leftMirrorPath, mirrorFillPaint);
        canvas.drawPath(leftMirrorPath, mirrorStrokePaint);

        // Правое боковое зеркало
        float rmLeft = cx + glassBotHalf + mirrorGap;
        float rmRight = rmLeft + mirrorW;
        float rmTop = lmTop;
        float rmBot = lmBot;
        canvas.drawLine(rmLeft + 2f * d, mirrorMidY + mirrorH * 0.18f, cx + glassBotHalf - 2f * d, mirrorMidY + mirrorH * 0.30f, armPaint);

        rightMirrorPath.reset();
        rightMirrorPath.moveTo(rmRight - mirrorW * 0.28f, rmTop);
        rightMirrorPath.lineTo(rmLeft, rmTop + mirrorH * 0.08f);
        rightMirrorPath.quadTo(rmLeft - 3f * d, mirrorMidY, rmLeft, rmBot);
        rightMirrorPath.lineTo(rmRight - mirrorW * 0.16f, rmBot);
        rightMirrorPath.quadTo(rmRight + 2f * d, rmBot - mirrorH * 0.04f, rmRight, rmBot - mirrorH * 0.28f);
        rightMirrorPath.lineTo(rmRight - mirrorW * 0.05f, rmTop + mirrorH * 0.22f);
        rightMirrorPath.quadTo(rmRight - mirrorW * 0.10f, rmTop, rmRight - mirrorW * 0.28f, rmTop);
        rightMirrorPath.close();
        canvas.drawPath(rightMirrorPath, mirrorFillPaint);
        canvas.drawPath(rightMirrorPath, mirrorStrokePaint);

        // Контур заднего стекла (трапеция со скруглением)
        glassPath.reset();
        float r = 12f * d;
        glassPath.moveTo(cx - glassTopHalf + r, topY);
        glassPath.lineTo(cx + glassTopHalf - r, topY);
        glassPath.quadTo(cx + glassTopHalf, topY, cx + glassTopHalf + 3f * d, topY + r);
        glassPath.lineTo(cx + glassBotHalf, botY - r);
        glassPath.quadTo(cx + glassBotHalf + 2f * d, botY, cx + glassBotHalf - r, botY);
        glassPath.lineTo(cx - glassBotHalf + r, botY);
        glassPath.quadTo(cx - glassBotHalf - 2f * d, botY, cx - glassBotHalf, botY - r);
        glassPath.lineTo(cx - glassTopHalf - 3f * d, topY + r);
        glassPath.quadTo(cx - glassTopHalf, topY, cx - glassTopHalf + r, topY);
        glassPath.close();
        canvas.drawPath(glassPath, glassFillPaint);
        canvas.drawPath(glassPath, glassStrokePaint);

        // Нити обогрева на заднем стекле (5 горизонтальных + 2 вертикальные шины)
        elementPath.reset();
        int lineCount = 5;
        float topLineY = topY + glassH * 0.18f;
        float botLineY = botY - glassH * 0.16f;
        float firstHalf = 0f;
        float lastHalf = 0f;
        float busOffset = 14f * d;

        for (int i = 0; i < lineCount; i++) {
            float frac = (lineCount == 1) ? 0.5f : (float) i / (lineCount - 1);
            float y = topLineY + (botLineY - topLineY) * frac;
            float tGlass = (y - topY) / glassH;
            float halfW = glassTopHalf + (glassBotHalf - glassTopHalf) * tGlass - busOffset;
            if (i == 0) {
                firstHalf = halfW;
            }
            if (i == lineCount - 1) {
                lastHalf = halfW;
            }
            elementPath.moveTo(cx - halfW, y);
            elementPath.lineTo(cx + halfW, y);
        }
        // Боковые вертикальные токоведущие шины
        elementPath.moveTo(cx - firstHalf, topLineY);
        elementPath.lineTo(cx - lastHalf, botLineY);
        elementPath.moveTo(cx + firstHalf, topLineY);
        elementPath.lineTo(cx + lastHalf, botLineY);

        // Элементы обогрева в левом зеркале (2 волнистые/горизонтальные линии + вертикальная дуга)
        addMirrorHeatingLines(elementPath, lmLeft + mirrorW * 0.22f, lmRight - mirrorW * 0.20f, lmTop + mirrorH * 0.30f, lmBot - mirrorH * 0.28f);
        // Элементы обогрева в правом зеркале
        addMirrorHeatingLines(elementPath, rmLeft + mirrorW * 0.20f, rmRight - mirrorW * 0.22f, rmTop + mirrorH * 0.30f, rmBot - mirrorH * 0.28f);

        if (heatingActive) {
            canvas.drawPath(elementPath, lineGlowPaint);
        }
        canvas.drawPath(elementPath, lineCorePaint);

        // Подписи под элементами
        float labelY = h * 0.87f;
        canvas.drawText("Лев. зеркало", (lmLeft + lmRight) * 0.5f, labelY, labelPaint);
        canvas.drawText("Заднее стекло", cx, labelY, labelPaint);
        canvas.drawText("Прав. зеркало", (rmLeft + rmRight) * 0.5f, labelY, labelPaint);

        // Небольшой бейдж состояния в правом верхнем углу схемы
        String badgeText = heatingActive ? "АКТИВНО" : "ВЫКЛ";
        float bw = badgeTextPaint.measureText(badgeText) + 22f * d;
        float bh = 22f * d;
        badgeRect.set(w - bw - 12f * d, 10f * d, w - 12f * d, 10f * d + bh);
        canvas.drawRoundRect(badgeRect, bh * 0.5f, bh * 0.5f, badgeFillPaint);
        Paint.FontMetrics fm = badgeTextPaint.getFontMetrics();
        float textY = badgeRect.centerY() - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(badgeText, badgeRect.centerX(), textY, badgeTextPaint);
    }

    private void addMirrorHeatingLines(Path path, float x1, float x2, float y1, float y2) {
        float midY = (y1 + y2) * 0.5f;
        path.moveTo(x1, y1);
        path.lineTo(x2, y1);
        path.moveTo(x1, midY);
        path.lineTo(x2, midY);
        path.moveTo(x1, y2);
        path.lineTo(x2, y2);
    }
}
