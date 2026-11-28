# Splash Video (Fabric, Minecraft 26.2)

Заменяет красную заставку Mojang при запуске игры на видео (кадры + звук).

## Сборка
Нужен JDK 25.

    gradle wrapper --gradle-version 9.5.1     # один раз, если нет gradlew
    ./gradlew build                            # Windows: gradlew.bat build

Готовый мод: `build/libs/splashvideo-1.0.0.jar` (без `-sources`) -> в папку `mods`.
Fabric API не нужен, только Fabric Loader 0.19.3+.

## Как поменять видео
    ffmpeg -i video.mp4 -vf "fps=20,scale=640:360" -q:v 7 src/main/resources/assets/splashvideo/frames/f%05d.jpg
    ffmpeg -i video.mp4 -vn -ac 2 -ar 32000 -c:a pcm_s16le src/main/resources/assets/splashvideo/intro.wav
и поправьте FRAME_COUNT в SplashVideo.java.
