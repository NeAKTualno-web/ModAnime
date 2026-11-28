package splashvideo;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.FloatControl;
import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Проигрывает видео (набор JPEG-кадров + WAV) вместо заставки Mojang при первом запуске игры.
 * Кадры декодируются в фоновом потоке, в основном потоке они только заливаются в одну DynamicTexture.
 * Звук идёт через javax.sound (не через звуковой движок Minecraft - он на этом этапе ещё не загружен).
 */
public final class SplashVideo {
    private static final Logger LOG = LoggerFactory.getLogger("splashvideo");

    // Должно совпадать с тем, что лежит в assets/splashvideo/frames
    private static final int W = 640;
    private static final int H = 360;
    private static final int FPS = 20;
    private static final int FRAME_COUNT = 1068;

    private static final Identifier TEXTURE_ID = Identifier.fromNamespaceAndPath("splashvideo", "video");

    private static final AtomicReference<NativeImage> PENDING = new AtomicReference<>();

    private static DynamicTexture texture;
    private static boolean hasFrame;
    private static boolean useImageIoFallback;

    private static volatile boolean started;
    private static volatile boolean finished;
    private static volatile long startNanos;
    private static volatile long lastRenderNanos;
    private static volatile Clip clip;

    private static Field fadeOutStartField;
    private static boolean fadeLookupDone;

    private SplashVideo() {}

    /** Вызывается из миксина в конце каждого кадра LoadingOverlay. */
    public static void render(GuiGraphicsExtractor graphics, LoadingOverlay overlay) {
        if (finished) {
            return; // видео показывается только один раз за запуск, дальше - обычная заставка
        }

        long now = System.nanoTime();
        lastRenderNanos = now;

        if (!started) {
            started = true;
            startNanos = now;
            Thread t = new Thread(SplashVideo::worker, "SplashVideo-Decoder");
            t.setDaemon(true);
            t.start();
        }

        Minecraft mc = Minecraft.getInstance();

        if (texture == null) {
            texture = new DynamicTexture(() -> "splashvideo video", W, H, true);
        }
        TextureManager tm = mc.getTextureManager();
        if (tm.getTexture(TEXTURE_ID) != texture) {
            tm.register(TEXTURE_ID, texture);
        }

        NativeImage img = PENDING.getAndSet(null);
        if (img != null) {
            try {
                NativeImage dst = texture.getPixels();
                if (dst != null) {
                    dst.copyFrom(img);
                    texture.upload();
                    hasFrame = true;
                }
            } finally {
                img.close();
            }
        }

        float alpha = fadeAlpha(overlay);
        applyVolume(alpha);
        if (alpha <= 0f) {
            finish();
            return;
        }
        int a = Math.min(255, Math.max(0, (int) (alpha * 255f)));

        int sw = graphics.guiWidth();
        int sh = graphics.guiHeight();

        // Чёрный фон на весь экран (перекрывает красную заставку Mojang)
        graphics.fill(0, 0, sw, sh, a << 24);

        if (hasFrame) {
            float scale = Math.min(sw / (float) W, sh / (float) H);
            int dw = Math.round(W * scale);
            int dh = Math.round(H * scale);
            int x = (sw - dw) / 2;
            int y = (sh - dh) / 2;
            graphics.blit(RenderPipelines.GUI_TEXTURED, TEXTURE_ID,
                    x, y, 0f, 0f, dw, dh, W, H, W, H, (a << 24) | 0xFFFFFF);
        }
    }

    /** 1.0 пока идёт загрузка, затем плавно до 0 вместе с ванильным затуханием (1 секунда). */
    private static float fadeAlpha(LoadingOverlay overlay) {
        try {
            if (!fadeLookupDone) {
                fadeLookupDone = true;
                Field f = LoadingOverlay.class.getDeclaredField("fadeOutStart");
                f.setAccessible(true);
                fadeOutStartField = f;
            }
            if (fadeOutStartField != null) {
                long start = fadeOutStartField.getLong(overlay);
                if (start > 0L) {
                    float t = (System.currentTimeMillis() - start) / 1000f;
                    return 1f - Math.min(1f, Math.max(0f, t));
                }
            }
        } catch (Throwable t) {
            fadeOutStartField = null;
            LOG.warn("Could not read LoadingOverlay.fadeOutStart, fade disabled", t);
        }
        return 1f;
    }

    private static void applyVolume(float alpha) {
        Clip c = clip;
        if (c == null) return;
        try {
            if (c.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                FloatControl gain = (FloatControl) c.getControl(FloatControl.Type.MASTER_GAIN);
                float db = (float) (20.0 * Math.log10(Math.max(alpha, 0.0001f)));
                gain.setValue(Math.min(gain.getMaximum(), Math.max(gain.getMinimum(), db)));
            }
        } catch (Throwable ignored) {
        }
    }

    private static void finish() {
        finished = true;
        stopAudio();
        NativeImage left = PENDING.getAndSet(null);
        if (left != null) left.close();
    }

    // ------------------------------------------------------------------ фоновый поток

    private static void worker() {
        startAudio();
        int last = -1;
        try {
            while (!finished) {
                long now = System.nanoTime();
                // Оверлей перестал рисоваться (закрыт) - выходим
                if (now - lastRenderNanos > 3_000_000_000L) {
                    break;
                }
                int idx = (int) (((now - startNanos) / 1_000_000L) * FPS / 1000L);
                if (idx >= FRAME_COUNT) idx = FRAME_COUNT - 1; // последний кадр держим
                if (idx != last) {
                    last = idx;
                    NativeImage img = decode(idx + 1);
                    if (img != null) {
                        NativeImage old = PENDING.getAndSet(img);
                        if (old != null) old.close();
                    }
                } else {
                    Thread.sleep(3);
                }
            }
        } catch (InterruptedException ignored) {
        } catch (Throwable t) {
            LOG.error("Splash video worker crashed", t);
        } finally {
            finished = true;
            stopAudio();
        }
    }

    private static NativeImage decode(int n) {
        String path = String.format("/assets/splashvideo/frames/f%05d.jpg", n);
        try (InputStream in = SplashVideo.class.getResourceAsStream(path)) {
            if (in == null) return null;
            byte[] data = in.readAllBytes();
            if (!useImageIoFallback) {
                try {
                    return NativeImage.read(new ByteArrayInputStream(data));
                } catch (Throwable t) {
                    LOG.warn("NativeImage can't read JPEG directly, switching to ImageIO fallback");
                    useImageIoFallback = true;
                }
            }
            BufferedImage bi = ImageIO.read(new ByteArrayInputStream(data));
            ByteArrayOutputStream png = new ByteArrayOutputStream(W * H * 3);
            ImageIO.write(bi, "png", png);
            return NativeImage.read(new ByteArrayInputStream(png.toByteArray()));
        } catch (Throwable t) {
            LOG.warn("Failed to decode frame {}", n, t);
            return null;
        }
    }

    private static void startAudio() {
        try (InputStream raw = SplashVideo.class.getResourceAsStream("/assets/splashvideo/intro.wav")) {
            if (raw == null) return;
            AudioInputStream ais = AudioSystem.getAudioInputStream(new BufferedInputStream(raw));
            Clip c = AudioSystem.getClip();
            c.open(ais);
            c.start();
            clip = c;
        } catch (Throwable t) {
            LOG.warn("Splash video audio unavailable", t);
        }
    }

    private static void stopAudio() {
        Clip c = clip;
        clip = null;
        if (c != null) {
            try {
                c.stop();
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
