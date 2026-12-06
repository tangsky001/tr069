package com.PilotACS.cpe.cloud;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 开源版边界：后端与前端源码不得出现本地光猫适配提交入口 */
class OpenSourceBoundaryTest {

    private static final List<String> FORBIDDEN = List.of(
            "/adaptation/" + "test", "/adaptation/" + "save", "/models/" + "capability-options");

    @Test
    void noLocalAdaptationEndpoints() throws IOException {
        List<String> hits = new java.util.ArrayList<>();
        for (Path dir : List.of(Path.of("src/main"), Path.of("web/src"))) {
            if (!Files.isDirectory(dir)) {
                continue;
            }
            try (Stream<Path> files = Files.walk(dir)) {
                for (Path f : files.filter(Files::isRegularFile).toList()) {
                    String text = new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1);
                    for (String token : FORBIDDEN) {
                        if (text.contains(token)) {
                            hits.add(f + " -> " + token);
                        }
                    }
                }
            }
        }
        assertEquals(List.of(), hits);
    }
}
