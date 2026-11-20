package com.jtxw.familyagent.interfaces.mcp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * @Author: jtxw
 * @Date: 2026/11/20 14:12:37
 * @Description: import_file 文件路径安全校验，限制 MCP Host 可导入的本地文件范围
 */
public class ImportFilePathValidator {
    /** 服务器本地可导入目录，均为绝对路径；空集合表示当前未放行任何目录。 */
    private final List<Path> allowedDirs;

    /**
     * 注入服务器侧配置的导入目录。
     *
     * @param allowedDirs 允许访问的目录，非空
     */
    public ImportFilePathValidator(List<Path> allowedDirs) {
        this.allowedDirs = allowedDirs;
    }

    /**
     * 校验导入文件是否位于允许目录内，并确认文件类型为 CSV 或 Excel
     *
     * @param filePath MCP 工具入参中的文件路径
     * @return 原始路径和解析后的绝对路径
     * @throws ToolExecutionException 文件不存在、越界或类型不受支持时抛出
     */
    public SafeImportFile validate(String filePath) {
        requireText(filePath, "filePath");
        String originalPath = filePath.trim();
        Path normalizedPath = Path.of(originalPath).toAbsolutePath().normalize();

        if (!Files.exists(normalizedPath)) {
            throw new ToolExecutionException("filePath 指向的文件不存在：" + filePath);
        }

        Path realPath;
        try {
            realPath = normalizedPath.toRealPath();
        } catch (IOException e) {
            throw new ToolExecutionException("无法解析 filePath：" + filePath, e);
        }

        boolean allowed = allowedDirs.stream()
                .map(this::toRealAllowedDir)
                .anyMatch(realPath::startsWith);
        if (!allowed) {
            throw new ToolExecutionException("filePath 不在允许的导入目录内。允许目录：" + allowedDirs);
        }
        if (!Files.isRegularFile(realPath)) {
            throw new ToolExecutionException("filePath 必须指向普通文件：" + filePath);
        }

        String lower = realPath.toString().toLowerCase(Locale.ROOT);
        if (!lower.endsWith(".csv") && !lower.endsWith(".xlsx") && !lower.endsWith(".xls")) {
            throw new ToolExecutionException("filePath 仅支持 CSV 或 Excel 文件");
        }
        return new SafeImportFile(originalPath, realPath);
    }

    /**
     * 比较路径时解析目录的链接，尚未建立的目录按规范化绝对路径处理。
     *
     * @param allowedDir 配置中的目录
     * @return 可供比较的目录路径
     */
    private Path toRealAllowedDir(Path allowedDir) {
        try {
            if (Files.exists(allowedDir)) {
                return allowedDir.toRealPath();
            }
            return allowedDir.toAbsolutePath().normalize();
        } catch (IOException e) {
            return allowedDir.toAbsolutePath().normalize();
        }
    }

    private void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new ToolExecutionException(name + " 不能为空，必须是非空字符串");
        }
    }

    /**
     * @Author: jtxw
     * @Date: 2026/11/20 14:12:37
     * @Description: 保存导入工具请求路径与通过服务器白名单检查后的实际文件路径
     * @param originalPath 用户提供的路径，已移除首尾空白
     * @param resolvedPath 校验后的真实绝对路径，非空
     */
    public record SafeImportFile(String originalPath, Path resolvedPath) {
    }
}
