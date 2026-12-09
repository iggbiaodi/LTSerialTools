package indi.lt.serialtool.global;

import javafx.application.Platform;
import javafx.embed.swing.SwingFXUtils;
import javafx.geometry.Rectangle2D;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.StackPane;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.ConvolveOp;
import java.awt.image.Kernel;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** 主窗口背景图。图片缩放和模糊只在设置改变时执行。 */
public final class BackgroundImageManager {
    public static final String KEY_IMAGE_PATH = "theme.background.imagePath";
    public static final String KEY_OPACITY = "theme.background.opacity";
    public static final String KEY_BLUR_RADIUS = "theme.background.blurRadius";
    public static final int DEFAULT_OPACITY = 25;
    public static final int DEFAULT_BLUR_RADIUS = 8;

    private static final Logger LOG = LogManager.getLogger(BackgroundImageManager.class);
    private static final String ACTIVE_STYLE_CLASS = "background-image-active";
    private static final int MAX_IMAGE_DIMENSION = 2048;
    private static final Path USER_IMAGE_DIR = Path.of(System.getProperty("user.home"), ".serialtool");
    private static final Set<String> IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "bmp", "gif");

    private final StackPane host;
    private final ImageView imageView = new ImageView();
    private final ExecutorService imageExecutor = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "background-image-loader");
        thread.setDaemon(true);
        return thread;
    });
    private final AtomicLong requestVersion = new AtomicLong();

    private String displayedPath = "";
    private int displayedBlurRadius = -1;

    public BackgroundImageManager(StackPane host) {
        this.host = host;
        host.getStyleClass().add("background-image-host");
        imageView.setManaged(false);
        imageView.setMouseTransparent(true);
        imageView.setSmooth(true);
        imageView.setVisible(false);
        host.getChildren().add(0, imageView);
        host.widthProperty().addListener((obs, oldValue, newValue) -> updateViewport());
        host.heightProperty().addListener((obs, oldValue, newValue) -> updateViewport());
    }

    public void loadSaved() {
        apply(
                ConfigManager.get(KEY_IMAGE_PATH, ""),
                ConfigManager.get(KEY_OPACITY, Integer.class, DEFAULT_OPACITY),
                ConfigManager.get(KEY_BLUR_RADIUS, Integer.class, DEFAULT_BLUR_RADIUS),
                false,
                false,
                null
        );
    }

    public void preview(String path, int opacity, int blurRadius, Consumer<String> onError) {
        apply(path, opacity, blurRadius, false, true, onError);
    }

    public void restoreSaved() {
        loadSaved();
    }

    public void saveAndApply(String path, int opacity, int blurRadius, Consumer<String> onError) {
        apply(path, opacity, blurRadius, true, false, onError);
    }

    private void apply(String path, int opacity, int blurRadius, boolean save, boolean preview, Consumer<String> onError) {
        String selectedPath = path == null ? "" : path.trim();
        int selectedOpacity = Math.clamp(opacity, 0, 100);
        int selectedBlur = Math.clamp(blurRadius, 0, 20);
        long version = requestVersion.incrementAndGet();

        if (selectedPath.isEmpty()) {
            imageView.setImage(null);
            imageView.setVisible(false);
            host.getStyleClass().remove(ACTIVE_STYLE_CLASS);
            displayedPath = "";
            displayedBlurRadius = -1;
            if (save) {
                saveSettings("", selectedOpacity, selectedBlur);
            }
            return;
        }

        final Path selectedFile;
        try {
            selectedFile = Path.of(selectedPath).toAbsolutePath().normalize();
        } catch (RuntimeException exception) {
            reportError(onError, version, exception);
            return;
        }
        boolean ownedFile = isOwnedImage(selectedFile);
        String normalizedPath = selectedFile.toString();

        if (selectedOpacity == 0 && (ownedFile || preview)) {
            imageView.setVisible(false);
            host.getStyleClass().remove(ACTIVE_STYLE_CLASS);
            if (save) {
                saveSettings(normalizedPath, selectedOpacity, selectedBlur);
            }
            return;
        }

        boolean shouldCopy = !preview && !ownedFile;
        if (!shouldCopy && normalizedPath.equals(displayedPath)
                && selectedBlur == displayedBlurRadius && imageView.getImage() != null) {
            showImage(selectedOpacity);
            if (save) {
                saveSettings(normalizedPath, selectedOpacity, selectedBlur);
            }
            return;
        }

        imageExecutor.execute(() -> {
            Path storedFile = null;
            boolean copied = false;
            try {
                storedFile = shouldCopy ? copyToUserDirectory(selectedFile) : selectedFile;
                copied = shouldCopy;
                if (version != requestVersion.get()) {
                    if (copied) {
                        Files.deleteIfExists(storedFile);
                    }
                    return;
                }
                BufferedImage processed = loadAndProcess(storedFile.toFile(), selectedOpacity == 0 ? 0 : selectedBlur);
                Image image = selectedOpacity == 0 ? null : SwingFXUtils.toFXImage(processed, null);
                if (version != requestVersion.get()) {
                    if (copied) {
                        Files.deleteIfExists(storedFile);
                    }
                    return;
                }
                String storedPath = storedFile.toString();
                boolean copiedFile = copied;
                Platform.runLater(() -> {
                    if (version != requestVersion.get()) {
                        if (copiedFile) {
                            deleteOwnedFileAsync(Path.of(storedPath));
                        }
                        return;
                    }
                    imageView.setImage(image);
                    displayedPath = image == null ? "" : storedPath;
                    displayedBlurRadius = image == null ? -1 : selectedBlur;
                    showImage(selectedOpacity);
                    if (save || copiedFile) {
                        saveSettings(storedPath, selectedOpacity, selectedBlur);
                    }
                });
            } catch (Exception exception) {
                if (copied && storedFile != null) {
                    try {
                        Files.deleteIfExists(storedFile);
                    } catch (IOException cleanupError) {
                        LOG.debug("临时背景图片清理失败", cleanupError);
                    }
                }
                reportError(onError, version, exception);
            }
        });
    }

    private static boolean isOwnedImage(Path path) {
        return path.getParent() != null
                && path.getParent().equals(USER_IMAGE_DIR)
                && path.getFileName().toString().startsWith("background-image-");
    }

    private static Path copyToUserDirectory(Path source) throws IOException {
        Files.createDirectories(USER_IMAGE_DIR);
        String name = source.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String extension = dot < 0 ? "img" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        if (!IMAGE_EXTENSIONS.contains(extension)) {
            extension = "img";
        }
        Path target = Files.createTempFile(USER_IMAGE_DIR, "background-image-", "." + extension);
        try {
            Files.copy(source, target, StandardCopyOption.REPLACE_EXISTING);
            return target;
        } catch (IOException exception) {
            Files.deleteIfExists(target);
            throw exception;
        }
    }

    private void deleteOwnedFileAsync(Path path) {
        if (!isOwnedImage(path)) {
            return;
        }
        imageExecutor.execute(() -> {
            if (path.toString().equals(ConfigManager.get(KEY_IMAGE_PATH, ""))) {
                return;
            }
            try {
                Files.deleteIfExists(path);
            } catch (IOException exception) {
                LOG.debug("旧背景图片清理失败: {}", path, exception);
            }
        });
    }

    private void reportError(Consumer<String> onError, long version, Exception exception) {
        LOG.warn("背景图片加载失败", exception);
        if (onError != null) {
            Platform.runLater(() -> {
                if (version == requestVersion.get()) {
                    onError.accept("背景图片无法打开，请选择 PNG、JPG、BMP 或 GIF 文件");
                }
            });
        }
    }

    private void showImage(int opacity) {
        imageView.setOpacity(opacity / 100.0);
        imageView.setVisible(opacity > 0);
        if (opacity > 0) {
            if (!host.getStyleClass().contains(ACTIVE_STYLE_CLASS)) {
                host.getStyleClass().add(ACTIVE_STYLE_CLASS);
            }
        } else {
            host.getStyleClass().remove(ACTIVE_STYLE_CLASS);
        }
        updateViewport();
    }

    private void updateViewport() {
        Image image = imageView.getImage();
        double width = host.getWidth();
        double height = host.getHeight();
        if (image == null || width <= 0 || height <= 0) {
            return;
        }
        double imageWidth = image.getWidth();
        double imageHeight = image.getHeight();
        double imageRatio = imageWidth / imageHeight;
        double viewportRatio = width / height;
        if (imageRatio > viewportRatio) {
            double cropWidth = imageHeight * viewportRatio;
            imageView.setViewport(new Rectangle2D((imageWidth - cropWidth) / 2, 0, cropWidth, imageHeight));
        } else {
            double cropHeight = imageWidth / viewportRatio;
            imageView.setViewport(new Rectangle2D(0, (imageHeight - cropHeight) / 2, imageWidth, cropHeight));
        }
        imageView.setFitWidth(width);
        imageView.setFitHeight(height);
    }

    private static BufferedImage loadAndProcess(File file, int blurRadius) throws IOException {
        if (!file.isFile()) {
            throw new IOException("图片文件不存在");
        }
        try (ImageInputStream input = ImageIO.createImageInputStream(file)) {
            if (input == null) {
                throw new IOException("无法读取图片");
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(input);
            if (!readers.hasNext()) {
                throw new IOException("不支持的图片格式");
            }
            ImageReader reader = readers.next();
            BufferedImage source;
            try {
                reader.setInput(input, false, true);
                int largestSide = Math.max(reader.getWidth(0), reader.getHeight(0));
                int sample = Math.max(1, (int) Math.ceil((double) largestSide / MAX_IMAGE_DIMENSION));
                ImageReadParam param = reader.getDefaultReadParam();
                param.setSourceSubsampling(sample, sample, 0, 0);
                source = reader.read(0, param);
            } finally {
                reader.dispose();
            }
            if (source == null) {
                throw new IOException("图片解码失败");
            }
            double scale = Math.min(1.0, (double) MAX_IMAGE_DIMENSION / Math.max(source.getWidth(), source.getHeight()));
            int width = Math.max(1, (int) Math.round(source.getWidth() * scale));
            int height = Math.max(1, (int) Math.round(source.getHeight() * scale));
            BufferedImage scaled = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
            Graphics2D graphics = scaled.createGraphics();
            try {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                graphics.drawImage(source, 0, 0, width, height, null);
            } finally {
                graphics.dispose();
            }
            return blurRadius == 0 ? scaled : blur(scaled, blurRadius);
        }
    }

    private static BufferedImage blur(BufferedImage source, int radius) {
        int size = radius * 2 + 1;
        float[] weights = new float[size];
        double sigma = Math.max(1.0, radius / 2.0);
        double total = 0;
        for (int i = 0; i < size; i++) {
            double distance = i - radius;
            weights[i] = (float) Math.exp(-(distance * distance) / (2 * sigma * sigma));
            total += weights[i];
        }
        for (int i = 0; i < size; i++) {
            weights[i] /= (float) total;
        }
        BufferedImage horizontal = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
        BufferedImage result = new BufferedImage(source.getWidth(), source.getHeight(), BufferedImage.TYPE_INT_ARGB);
        new ConvolveOp(new Kernel(size, 1, weights), ConvolveOp.EDGE_NO_OP, null).filter(source, horizontal);
        new ConvolveOp(new Kernel(1, size, weights), ConvolveOp.EDGE_NO_OP, null).filter(horizontal, result);
        return result;
    }

    private void saveSettings(String path, int opacity, int blurRadius) {
        String previousPath = ConfigManager.get(KEY_IMAGE_PATH, "");
        ConfigManager.put(KEY_IMAGE_PATH, path);
        ConfigManager.put(KEY_OPACITY, String.valueOf(opacity));
        ConfigManager.put(KEY_BLUR_RADIUS, String.valueOf(blurRadius));
        ConfigManager.save();
        if (!previousPath.isBlank() && !previousPath.equals(path)) {
            try {
                deleteOwnedFileAsync(Path.of(previousPath).toAbsolutePath().normalize());
            } catch (RuntimeException exception) {
                LOG.debug("旧背景图片路径无效: {}", previousPath, exception);
            }
        }
    }
}
