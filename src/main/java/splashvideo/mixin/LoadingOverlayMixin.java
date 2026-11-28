package splashvideo.mixin;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.LoadingOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import splashvideo.SplashVideo;

/**
 * Ванильная логика оверлея (прогресс загрузки, затухание, закрытие) остаётся как есть.
 * Мы только рисуем видео ПОВЕРХ стандартной заставки Mojang в конце кадра.
 */
@Mixin(LoadingOverlay.class)
public class LoadingOverlayMixin {

    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void splashvideo$drawVideo(GuiGraphicsExtractor graphics, int mouseX, int mouseY,
                                       float partialTick, CallbackInfo ci) {
        SplashVideo.render(graphics, (LoadingOverlay) (Object) this);
    }
}
