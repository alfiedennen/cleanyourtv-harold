package com.gathin.tvhome;

import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;

import java.time.LocalDate;

/**
 * The "valley" backdrop: sky, sun or moon, three hills and a cottage, drawn once per minute into a
 * bitmap by {@link SkyView} (sky_style "valley"). From 1 December to 6 January it is festive: snowy hills,
 * lights on the cottage, a snowman and a tree, and a full moon with a sleigh at night.
 *
 * Ported from Cosy Home TV by Oliver Roberts (https://github.com/oliverjwroberts/cosy-home-tv, MIT):
 * the scene art and palettes are his. Here the animated layers (twinkling stars, drifting clouds, chimney
 * smoke, breathing lights, snow) are baked into one still frame, so the launcher keeps its rule of never
 * animating a full-screen backdrop on a weak GPU.
 */
final class Valley {

    enum Phase { DAWN, DAY, DUSK, NIGHT }

    static final float W = 1920f, H = 1080f;

    /** Dawn runs from 40 min before sunrise to 50 after; dusk from 50 before sunset to 40 after. */
    static Phase phaseFor(int minute, int sunrise, int sunset) {
        if (minute >= sunrise - 40 && minute < sunrise + 50) return Phase.DAWN;
        if (minute >= sunrise + 50 && minute < sunset - 50) return Phase.DAY;
        if (minute >= sunset - 50 && minute < sunset + 40) return Phase.DUSK;
        return Phase.NIGHT;
    }

    /** Fixed times when there is no location: dawn 06:20, day 07:50, dusk 18:10, night 19:40. */
    static Phase phaseFor(int minute) {
        if (minute >= 6 * 60 + 20 && minute < 7 * 60 + 50) return Phase.DAWN;
        if (minute >= 7 * 60 + 50 && minute < 18 * 60 + 10) return Phase.DAY;
        if (minute >= 18 * 60 + 10 && minute < 19 * 60 + 40) return Phase.DUSK;
        return Phase.NIGHT;
    }

    /** Festive mode: "on", "off", or anything else (auto) for 1 December to 6 January. */
    static boolean festive(String mode, LocalDate today) {
        if ("on".equalsIgnoreCase(mode)) return true;
        if ("off".equalsIgnoreCase(mode)) return false;
        return today.getMonthValue() == 12 || (today.getMonthValue() == 1 && today.getDayOfMonth() <= 6);
    }

    /** Whether the phase's sky is bright enough that white text needs a scrim behind it. */
    static boolean bright(Phase p) {
        return p == Phase.DAY;
    }

    /** Sky stops, three hill colours, window colour, window glow strength, dark clock text. */
    private static final class Palette {
        final int s1, s2, s3, h1, h2, h3, win;
        final float glow;
        final boolean darkText;

        Palette(int s1, int s2, int s3, int h1, int h2, int h3, int win, float glow, boolean darkText) {
            this.s1 = s1;
            this.s2 = s2;
            this.s3 = s3;
            this.h1 = h1;
            this.h2 = h2;
            this.h3 = h3;
            this.win = win;
            this.glow = glow;
            this.darkText = darkText;
        }
    }

    /**
     * The festive extras: the snow-lit rim of each hill, the colour of the trees and of the
     * cottage, the snowman and its shadow, chimney smoke, how brightly the lights shine (0 = off)
     * and how strongly the snow shows.
     */
    private static final class Winter {
        final Palette pal;
        final int r1, r2, r3, ink, cottage, snowman, snowShade, smoke;
        final float lights, flakes;

        Winter(Palette pal, int r1, int r2, int r3, int ink, int cottage, int snowman, int snowShade,
               int smoke, float lights, float flakes) {
            this.pal = pal;
            this.r1 = r1;
            this.r2 = r2;
            this.r3 = r3;
            this.ink = ink;
            this.cottage = cottage;
            this.snowman = snowman;
            this.snowShade = snowShade;
            this.smoke = smoke;
            this.lights = lights;
            this.flakes = flakes;
        }
    }

    private static final Palette DAWN = new Palette(0xFF2E3A6B, 0xFFC98A9A, 0xFFF6C99A,
            0xFF7C6A93, 0xFF54497A, 0xFF2E2A4E, 0xFFFFC27A, 0.5f, false);
    private static final Palette DAY = new Palette(0xFF4F9CCB, 0xFF93C6E4, 0xFFD8EEF6,
            0xFF8DB59A, 0xFF64957A, 0xFF3F6E55, 0xFF2B3A40, 0f, true);
    private static final Palette DUSK = new Palette(0xFF2F2350, 0xFFB4506A, 0xFFF2A65A,
            0xFF7A4560, 0xFF4E2C4A, 0xFF24162E, 0xFFFFB35C, 0.75f, false);
    private static final Palette NIGHT = new Palette(0xFF04060E, 0xFF0B1230, 0xFF1A2550,
            0xFF161D36, 0xFF0E1326, 0xFF070A14, 0xFFFFB35C, 1f, false);

    private static final Winter WINTER_DAWN = new Winter(new Palette(0xFF2E3A6B, 0xFFC98A9A, 0xFFF6C99A,
            0xFFC9A9BE, 0xFF8A779F, 0xFF4E4573, 0xFFFFC27A, 0.5f, false),
            0xFFF6DCE6, 0xFFC2AECB, 0xFF8E80AE, 0xFF2E2A4E, 0xFF2E2A4E, 0xFFF3DEE7, 0xFFC7AFC8,
            0xFFE6DCEB, 0.7f, 0.75f);
    private static final Winter WINTER_DAY = new Winter(new Palette(0xFF5E9CC8, 0xFFA9CFE6, 0xFFE6F2F8,
            0xFFF4F8FB, 0xFFDCE7F0, 0xFFBACBDB, 0xFFF6D7A0, 0f, true),
            0xFFFFFFFF, 0xFFF4F8FB, 0xFFDCE7F0, 0xFF2F5D49, 0xFF7A3E36, 0xFFFFFFFF, 0xFFC9D7E4,
            0xFFFFFFFF, 0f, 0.95f);
    private static final Winter WINTER_DUSK = new Winter(new Palette(0xFF2F2350, 0xFFB4506A, 0xFFF2A65A,
            0xFFB07D97, 0xFF6E4769, 0xFF3A2540, 0xFFFFB35C, 0.75f, false),
            0xFFE9B9C6, 0xFF9C6B8C, 0xFF5E3D60, 0xFF24162E, 0xFF24162E, 0xFFE2BFCD, 0xFFA98199,
            0xFFE0CCDA, 0.9f, 0.7f);
    private static final Winter WINTER_NIGHT = new Winter(new Palette(0xFF04060E, 0xFF0B1230, 0xFF1A2550,
            0xFF2E3D66, 0xFF1F2A4D, 0xFF121933, 0xFFFFB35C, 1f, false),
            0xFF5A6C9E, 0xFF3A4A78, 0xFF26325A, 0xFF080B17, 0xFF080B17, 0xFF9AA6CC, 0xFF6B789F,
            0xFF9BA3C4, 1f, 0.85f);

    private static final float[][] STARS = {
            {180, 90, 2}, {420, 180, 1.6f}, {690, 70, 2.2f}, {930, 150, 1.4f}, {1150, 60, 2},
            {1320, 130, 1.5f}, {1720, 90, 2.2f}, {1830, 260, 1.4f}, {1080, 300, 1.4f}, {820, 380, 1.2f},
            {1620, 400, 1.3f}, {560, 330, 1.2f}, {300, 420, 1.1f}, {1240, 240, 1.2f}, {80, 250, 1.5f}};
    /** Cloud puffs as {cx, cy, rx, ry}. */
    private static final float[][] CLOUDS = {
            {420, 260, 130, 34}, {500, 240, 90, 40}, {1000, 380, 160, 30}, {1080, 362, 80, 34}, {1760, 430, 120, 26}};

    private static final int[] BULB_COLOURS = {0xFFFF5A5F, 0xFFFFC94A, 0xFF4FD18B, 0xFF5AB4FF};
    /** The lights along the eaves, in two swags, and on the Christmas tree, as {x, y, radius}. */
    private static final float[][] BULBS = bulbs();
    /** Snowflakes as {x, y, radius}, scattered with a fixed seed. */
    private static final float[][] FLAKES = flakes();

    private final Phase phase;
    private final Palette pal;
    /** The festive extras, or null outside the festive season. */
    private final Winter winter;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path farTop = new Path(), midTop = new Path(), nearTop = new Path();
    private final Path far, mid, near;

    Valley(Phase phase, boolean festive) {
        this.phase = phase;
        winter = !festive ? null : phase == Phase.DAWN ? WINTER_DAWN : phase == Phase.DAY ? WINTER_DAY
                : phase == Phase.DUSK ? WINTER_DUSK : WINTER_NIGHT;
        pal = winter != null ? winter.pal
                : phase == Phase.DAWN ? DAWN : phase == Phase.DAY ? DAY : phase == Phase.DUSK ? DUSK : NIGHT;
        farTop.moveTo(0, 720);
        farTop.cubicTo(240, 640, 420, 660, 640, 700);
        farTop.cubicTo(860, 740, 1040, 640, 1280, 650);
        farTop.cubicTo(1500, 660, 1700, 720, 1920, 690);
        far = closeToBottom(farTop);
        midTop.moveTo(0, 820);
        midTop.cubicTo(260, 760, 520, 790, 760, 820);
        midTop.cubicTo(1000, 850, 1240, 760, 1500, 770);
        midTop.cubicTo(1700, 778, 1820, 800, 1920, 790);
        mid = closeToBottom(midTop);
        nearTop.moveTo(0, 940);
        nearTop.cubicTo(300, 880, 640, 900, 900, 930);
        nearTop.cubicTo(1160, 960, 1440, 900, 1700, 905);
        nearTop.cubicTo(1800, 907, 1880, 915, 1920, 920);
        near = closeToBottom(nearTop);

    }

    private static Path closeToBottom(Path top) {
        Path p = new Path(top);
        p.lineTo(W, H);
        p.lineTo(0, H);
        p.close();
        return p;
    }

    /** Colour of the nearest hill, used to fill the strip a lifted scene leaves along the bottom. */
    int groundColour() {
        return pal.h3;
    }

    /** Draws the whole scene on a canvas already scaled to the 1920x1080 design space. */
    void draw(Canvas c) {
        drawStill(c);
        if (phase == Phase.NIGHT || phase == Phase.DUSK) stars(c, phase == Phase.NIGHT ? 1f : 0.35f);
        if (phase == Phase.DAWN || phase == Phase.DAY) clouds(c);
        if (phase != Phase.DAY || winter != null) smoke(c);
        if (winter != null) {
            lights(c);
            snow(c);
        }
    }

    private void stars(Canvas c, float strength) {
        paint.setColor(0xFFFFFFFF);
        for (int i = 0; i < STARS.length; i++) {
            float[] st = STARS[i];
            float twinkle = i % 2 == 0 ? 1f : 0.82f;
            paint.setAlpha(Math.round(240 * strength * twinkle));
            c.drawCircle(st[0], st[1], st[2], paint);
        }
    }

    private void clouds(Canvas c) {
        paint.setColor(0xFFFFFFFF);
        paint.setAlpha(phase == Phase.DAY ? 150 : 120);
        for (float[] cl : CLOUDS) {
            c.drawOval(cl[0] - cl[2] + 50, cl[1] - cl[3], cl[0] + cl[2] + 50, cl[1] + cl[3], paint);
        }
    }

    private void smoke(Canvas c) {
        int rgb = winter != null ? winter.smoke & 0xFFFFFF : 0xD8D2E2;
        float[] ts = {0.15f, 0.45f, 0.75f};
        for (float t : ts) {
            float alpha = t < 0.2f ? t / 0.2f * 0.45f : 0.45f * (1 - (t - 0.2f) / 0.8f);
            paint.setColor((Math.round(alpha * 255) << 24) | rgb);
            c.drawCircle(1595 + 34 * t, 680 - 130 * t, 10 * (0.6f + 1.1f * t), paint);
        }
    }

    private void lights(Canvas c) {
        float lit = winter.lights;
        for (int i = 0; i < BULBS.length; i++) {
            float[] b = BULBS[i];
            int rgb = BULB_COLOURS[(i < 8 ? i : i + 2) % 4] & 0xFFFFFF;
            if (lit > 0) {
                paint.setColor((Math.round(0.34f * lit * 255) << 24) | rgb);
                c.drawCircle(b[0], b[1], b[2] * 2.5f, paint);
            }
            paint.setColor((lit > 0 ? 0xFF000000 : 0x8C000000) | rgb);
            c.drawCircle(b[0], b[1], b[2], paint);
        }
    }

    private void snow(Canvas c) {
        paint.setColor(0xFFFFFFFF);
        paint.setAlpha(Math.round(255 * winter.flakes * 0.8f));
        for (float[] f : FLAKES) c.drawCircle(f[0], f[1], f[2], paint);
    }

    // ---- the still layers -------------------------------------------------------------------------

    private void drawStill(Canvas c) {
        paint.setShader(new LinearGradient(0, 0, 0, H, new int[]{pal.s1, pal.s2, pal.s3},
                new float[]{0f, 0.6f, 1f}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, W, H, paint);
        paint.setShader(null);

        switch (phase) {
            case DAWN:
                glowDisc(c, 1180, 660, 68, 0xFFFFE2B4, 0xFFFFD9A0, 0.35f);
                break;
            case DAY:
                glowDisc(c, 1500, 200, 66, 0xFFFFF8E2, 0xFFFFF6D6, 0.55f);
                break;
            case DUSK:
                glowDisc(c, 820, 706, 80, 0xFFFFC27E, 0xFFFFB46B, 0.45f);
                break;
            case NIGHT:
                if (winter != null) {
                    fullMoon(c);
                    break;
                }
                glow(c, 1480, 230, 54, 0xFFF1EAD8, 0.16f);
                // The crescent: the moon's disc less an offset shadow disc, so the unlit part
                // never reaches past the moon's edge.
                Path moon = new Path();
                moon.addCircle(1480, 230, 54, Path.Direction.CW);
                Path shadow = new Path();
                shadow.addCircle(1502, 216, 48, Path.Direction.CW);
                moon.op(shadow, Path.Op.DIFFERENCE);
                fill(c, moon, 0xFFF1EAD8);
                break;
        }

        fill(c, far, pal.h1);
        rim(c, farTop, 1);
        fill(c, mid, pal.h2);
        rim(c, midTop, 2);

        if (pal.glow > 0) {
            int a = Math.round(pal.glow * 0x99);
            int core = (a << 24) | (pal.win & 0xFFFFFF);
            paint.setShader(new RadialGradient(1564, 746, 110, core, pal.win & 0xFFFFFF, Shader.TileMode.CLAMP));
            c.drawCircle(1564, 746, 110, paint);
            paint.setShader(null);
        }

        if (winter != null) {
            festiveCottage(c);
        } else {
            // Cottage, chimney and a few trees on the middle ridge.
            paint.setColor(pal.h3);
            c.drawRect(1520, 722, 1610, 778, paint);
            c.drawPath(roof(), paint);
            c.drawRect(1588, 690, 1601, 716, paint);
            tree(c, 1650, 782, 34, 54);
            tree(c, 1690, 784, 38, 68);
            tree(c, 1468, 780, 28, 42);
            paint.setColor(pal.win);
            c.drawRect(1540, 738, 1558, 754, paint);
            c.drawRect(1570, 738, 1588, 754, paint);
        }

        fill(c, near, pal.h3);
        rim(c, nearTop, 3);
    }

    private static Path roof() {
        Path roof = new Path();
        roof.moveTo(1508, 726);
        roof.lineTo(1565, 684);
        roof.lineTo(1622, 726);
        roof.close();
        return roof;
    }

    /** The bright line of snow along the top of a hill, in the festive scenes only. */
    private void rim(Canvas c, Path top, int which) {
        if (winter == null) return;
        int color = which == 1 ? winter.r1 : which == 2 ? winter.r2 : winter.r3;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(4);
        paint.setColor((color & 0xFFFFFF) | 0xCC000000);
        c.drawPath(top, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private void festiveCottage(Canvas c) {
        Winter w = winter;

        // The snowman, to the left of the cottage.
        paint.setColor(w.snowShade);
        c.drawOval(1396, 784, 1440, 792, paint);
        paint.setColor(w.snowman);
        c.drawCircle(1418, 772, 16, paint);
        c.drawCircle(1418, 748, 11.5f, paint);
        c.drawCircle(1418, 730, 8.5f, paint);
        paint.setColor(w.ink);
        c.drawRoundRect(1409, 712, 1427, 725, 1.5f, 1.5f, paint);
        c.drawRoundRect(1405, 723, 1431, 726.5f, 1.5f, 1.5f, paint);
        c.drawCircle(1414.5f, 727.5f, 1.3f, paint);
        c.drawCircle(1420.5f, 727.5f, 1.3f, paint);
        c.drawCircle(1418, 749, 1.6f, paint);
        c.drawCircle(1418, 757, 1.6f, paint);
        paint.setColor(0xFFC8333B);
        c.drawRoundRect(1408, 736, 1428, 741, 2.5f, 2.5f, paint);
        c.drawRoundRect(1421, 738, 1426, 751, 2, 2, paint);
        Path nose = new Path();
        nose.moveTo(1420, 730);
        nose.lineTo(1431, 732);
        nose.lineTo(1420, 734);
        nose.close();
        fill(c, nose, 0xFFF08A24);

        // The cottage, with snow on the roof and chimney and a wreath on the gable.
        paint.setColor(w.cottage);
        c.drawRect(1520, 722, 1610, 778, paint);
        c.drawPath(roof(), paint);
        c.drawRect(1588, 690, 1601, 716, paint);
        fill(c, poly(1502, 729, 1565, 680, 1628, 729, 1621, 732, 1613, 728, 1605, 731, 1565, 692,
                1525, 731, 1517, 728, 1509, 732), w.r1);
        paint.setColor(w.r1);
        c.drawRoundRect(1585, 685, 1604, 692, 3.5f, 3.5f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(3.5f);
        paint.setColor(0xFF2F7A4E);
        c.drawCircle(1565, 709, 6.5f, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0xFFD23A3A);
        c.drawCircle(1562.5f, 715, 2, paint);
        c.drawCircle(1567.5f, 715, 2, paint);

        paint.setColor(pal.win);
        c.drawRect(1540, 738, 1558, 754, paint);
        c.drawRect(1570, 738, 1588, 754, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.6f);
        paint.setColor((w.cottage & 0xFFFFFF) | 0x99000000);
        c.drawLine(1549, 738, 1549, 754, paint);
        c.drawLine(1540, 746, 1558, 746, paint);
        c.drawLine(1579, 738, 1579, 754, paint);
        c.drawLine(1570, 746, 1588, 746, paint);

        // The wire the eaves lights hang from. The bulbs go on each frame, so they can twinkle.
        Path wire = new Path();
        wire.moveTo(1510, 729);
        wire.quadTo(1537, 745, 1565, 729);
        wire.quadTo(1593, 745, 1620, 729);
        paint.setStrokeWidth(1.2f);
        paint.setColor(0xB31A1A1A);
        c.drawPath(wire, paint);
        paint.setStyle(Paint.Style.FILL);

        // Two snowy pines and a Christmas tree with a gold garland and a star.
        snowyTree(c, 1650, 782, 34, 54);
        snowyTree(c, 1468, 780, 28, 42);
        paint.setColor(w.ink);
        tree(c, 1690, 784, 38, 68);
        Path garland = new Path();
        garland.moveTo(1700, 742);
        garland.quadTo(1709, 748, 1716, 740);
        garland.moveTo(1696, 758);
        garland.quadTo(1709, 766, 1721, 756);
        garland.moveTo(1693, 774);
        garland.quadTo(1709, 782, 1725, 772);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.3f);
        paint.setColor(0xCCFFD35A);
        c.drawPath(garland, paint);
        paint.setStyle(Paint.Style.FILL);
        if (w.lights > 0) glow(c, 1709, 712, 8.5f, 0xFFFFD35A, 0.7f * w.lights);
        fill(c, star(1709, 711, 8), 0xFFFFD35A);
    }

    /** A full moon for Christmas Eve, with a sleigh and two reindeer across it. */
    private void fullMoon(Canvas c) {
        glow(c, 1480, 230, 73, 0xFFF1EAD8, 0.22f);
        paint.setColor(0xFFF1EAD8);
        c.drawCircle(1480, 230, 66, paint);
        paint.setColor(0xFFE2D9C2);
        c.drawCircle(1458, 212, 9, paint);
        c.drawCircle(1500, 250, 6, paint);
        c.drawCircle(1505, 205, 4, paint);

        int ink = winter.ink;
        c.save();
        c.translate(1420, 236);
        c.scale(0.56f, 0.56f);
        Path body = poly(0, -8, 8, 12, 20, 18, 56, 18, 70, 8, 72, -2, 58, 2, 54, -4, 22, -4, 16, -14);
        fill(c, body, ink);
        paint.setColor(ink);
        c.drawCircle(34, -14, 6, paint);
        c.drawRoundRect(27, -10, 43, 0, 4, 4, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(3);
        Path runner = new Path();
        runner.moveTo(-6, 26);
        runner.lineTo(66, 26);
        runner.quadTo(78, 26, 80, 16);
        c.drawPath(runner, paint);
        paint.setStrokeWidth(1.6f);
        Path reins = new Path();
        reins.moveTo(58, -2);
        reins.quadTo(90, 6, 126, -10);
        reins.quadTo(150, 0, 178, -10);
        c.drawPath(reins, paint);
        paint.setStyle(Paint.Style.FILL);
        reindeer(c, 118, ink);
        reindeer(c, 172, ink);
        paint.setStrokeCap(Paint.Cap.BUTT);
        c.restore();
    }

    private void reindeer(Canvas c, float dx, int ink) {
        c.save();
        c.translate(dx, 0);
        paint.setColor(ink);
        c.drawOval(-21, -8.5f, 21, 8.5f, paint);
        fill(c, poly(13, -5, 24, -19, 31, -16, 21, 2), ink);
        c.drawOval(23.5f, -22.5f, 38.5f, -13.5f, paint);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(2.4f);
        Path antlers = new Path();
        antlers.moveTo(27, -21);
        antlers.lineTo(23, -33);
        antlers.lineTo(18, -37);
        antlers.moveTo(23, -33);
        antlers.lineTo(29, -39);
        antlers.moveTo(29, -21);
        antlers.lineTo(28, -31);
        antlers.lineTo(33, -35);
        c.drawPath(antlers, paint);
        paint.setStrokeWidth(3);
        c.drawLine(14, 4, 30, 9, paint);
        c.drawLine(12, 5, 27, 14, paint);
        c.drawLine(-16, 4, -32, 9, paint);
        c.drawLine(-14, 5, -30, 14, paint);
        paint.setStyle(Paint.Style.FILL);
        c.restore();
    }

    private void glowDisc(Canvas c, float x, float y, float r, int disc, int glow, float glowAlpha) {
        glow(c, x, y, r, glow, glowAlpha);
        paint.setColor(disc);
        c.drawCircle(x, y, r, paint);
    }

    /** The soft halo around a disc of radius r, without the disc itself. */
    private void glow(Canvas c, float x, float y, float r, int color, float alpha) {
        int a = Math.round(alpha * 255) << 24;
        paint.setShader(new RadialGradient(x, y, r * 2.6f, a | (color & 0xFFFFFF), color & 0xFFFFFF, Shader.TileMode.CLAMP));
        c.drawCircle(x, y, r * 2.6f, paint);
        paint.setShader(null);
    }

    private void tree(Canvas c, float x, float baseY, float w, float h) {
        Path p = new Path();
        p.moveTo(x, baseY);
        p.lineTo(x + w / 2, baseY - h);
        p.lineTo(x + w, baseY);
        p.close();
        c.drawPath(p, paint);
    }

    /** A pine with snow on its top third, the snow's lower edge zigzagged. */
    private void snowyTree(Canvas c, float x, float baseY, float w, float h) {
        paint.setColor(winter.ink);
        tree(c, x, baseY, w, h);
        float ax = x + w / 2, ay = baseY - h, cy = ay + h * 0.36f, hw = w / 2 * 0.36f;
        fill(c, poly(ax, ay, ax - hw, cy, ax - hw / 3, cy - 4, ax, cy + 1, ax + hw / 3, cy - 4, ax + hw, cy),
                winter.r1);
    }

    private static Path poly(float... xy) {
        Path p = new Path();
        p.moveTo(xy[0], xy[1]);
        for (int i = 2; i < xy.length; i += 2) p.lineTo(xy[i], xy[i + 1]);
        p.close();
        return p;
    }

    private static Path star(float cx, float cy, float r) {
        float[] xy = new float[20];
        for (int i = 0; i < 10; i++) {
            double a = -Math.PI / 2 + i * Math.PI / 5;
            float rr = i % 2 == 0 ? r : r * 0.45f;
            xy[2 * i] = cx + rr * (float) Math.cos(a);
            xy[2 * i + 1] = cy + rr * (float) Math.sin(a);
        }
        return poly(xy);
    }

    private void fill(Canvas c, Path p, int color) {
        paint.setColor(color);
        c.drawPath(p, paint);
    }

    private static float[][] bulbs() {
        float[] ts = {0.14f, 0.38f, 0.62f, 0.86f};
        float[][] out = new float[15][];
        int n = 0;
        for (int swag = 0; swag < 2; swag++) {
            float x0 = 1510 + swag * 55, x1 = x0 + 27.5f, x2 = x0 + 55;
            for (float t : ts) {
                float u = 1 - t;
                out[n++] = new float[]{u * u * x0 + 2 * u * t * x1 + t * t * x2,
                        u * u * 729 + 2 * u * t * 745 + t * t * 729 + 2, 3.2f};
            }
        }
        float[][] tree = {{1703, 741}, {1714, 751}, {1699, 762}, {1719, 770}, {1708, 777}, {1693, 778}, {1724, 781}};
        for (float[] b : tree) out[n++] = new float[]{b[0], b[1], 2.8f};
        return out;
    }

    private static float[][] flakes() {
        java.util.Random r = new java.util.Random(25);
        float[][] out = new float[40][];
        for (int i = 0; i < out.length; i++) {
            out[i] = new float[]{r.nextFloat() * W, r.nextFloat() * (H * 0.85f), 1.4f + r.nextFloat() * 2.2f};
        }
        return out;
    }
}
