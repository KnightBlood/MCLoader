package dev.mcloader.compat.aw;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 从目录递归收集 {@code *.accesswidener}，用系统属性 {@code -Dmcloader.accesswidener.dir=<path>} 指定。
 *
 * <p>这是开发期/自测用的实现。生产环境应换成读 mod 发现结果的实现（见 {@link ModAccessWidenerSource}）。
 * 保留它的价值：不用起游戏就能验证「解析 → 索引 → 施加」整条链。
 */
public final class DirectoryAccessWidenerSource implements ModAccessWidenerSource {

    public static final String PROPERTY = "mcloader.accesswidener.dir";

    private static final Logger LOGGER = LoggerFactory.getLogger("MCLoader/AW");

    @Override
    public List<AccessWidenerFile> discover() {
        var configured = System.getProperty(PROPERTY);
        if (configured == null || configured.isBlank()) {
            return List.of();
        }

        var root = Path.of(configured);
        if (!Files.isDirectory(root)) {
            LOGGER.warn("{} points to a non-directory: {}", PROPERTY, root);
            return List.of();
        }

        var out = new ArrayList<AccessWidenerFile>();
        try (var stream = Files.walk(root)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().endsWith(".accesswidener"))
                    .sorted()
                    .forEach(path -> {
                        try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                            out.add(AccessWidenerParser.parse(root.relativize(path).toString(), reader));
                        } catch (IOException e) {
                            throw new UncheckedIOException(e);
                        }
                    });
        } catch (IOException e) {
            LOGGER.error("Failed to scan {} at {}", PROPERTY, root, e);
            return List.of();
        }
        return out;
    }
}
