package com.jtxw.familyagent.interfaces.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 14:39:16
 * @Description: 验证 MCP 导入的文件类型和目录边界，覆盖符号链接指向白名单外文件的情况
 */
class ImportFilePathValidatorTest {
    /** 每个测试独立使用的临时文件根目录，测试结束后自动清理。 */
    @TempDir
    private Path tempDir;

    @Test
    void shouldAcceptCsvFileUnderAllowedDirectory() throws IOException {
        Path importsDir = Files.createDirectory(tempDir.resolve("imports"));
        Path importFile = Files.createFile(importsDir.resolve("orders.csv"));
        ImportFilePathValidator validator = new ImportFilePathValidator(List.of(importsDir));

        assertThat(validator.validate(importFile.toString()).resolvedPath()).isEqualTo(importFile.toRealPath());
    }

    @Test
    void shouldRejectFileOutsideAllowedDirectory() throws IOException {
        Path importsDir = Files.createDirectory(tempDir.resolve("imports"));
        Path privateFile = Files.createFile(tempDir.resolve("orders.csv"));
        ImportFilePathValidator validator = new ImportFilePathValidator(List.of(importsDir));

        assertThatThrownBy(() -> validator.validate(privateFile.toString()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("不在允许的导入目录内");
    }

    @Test
    void shouldRejectUnsupportedFileType() throws IOException {
        Path importsDir = Files.createDirectory(tempDir.resolve("imports"));
        Path importFile = Files.createFile(importsDir.resolve("orders.txt"));
        ImportFilePathValidator validator = new ImportFilePathValidator(List.of(importsDir));

        assertThatThrownBy(() -> validator.validate(importFile.toString()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("仅支持 CSV 或 Excel 文件");
    }

    @Test
    void shouldRejectSymlinkEscapingAllowedDirectory() throws IOException {
        Path importsDir = Files.createDirectory(tempDir.resolve("imports"));
        Path privateFile = Files.createFile(tempDir.resolve("orders.csv"));
        Path symlink = importsDir.resolve("link.csv");
        try {
            Files.createSymbolicLink(symlink, privateFile);
        } catch (UnsupportedOperationException | IOException | SecurityException exception) {
            // Windows 未开启开发者模式时，普通账户可能无法建立符号链接。
            assumeTrue(false, () -> "运行环境无法建立符号链接：" + exception.getMessage());
        }
        ImportFilePathValidator validator = new ImportFilePathValidator(List.of(importsDir));

        assertThatThrownBy(() -> validator.validate(symlink.toString()))
                .isInstanceOf(ToolExecutionException.class)
                .hasMessageContaining("不在允许的导入目录内");
    }
}
