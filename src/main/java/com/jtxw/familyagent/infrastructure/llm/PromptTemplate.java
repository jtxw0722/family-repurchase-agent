package com.jtxw.familyagent.infrastructure.llm;

import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** 只从固定的 classpath 资源加载模板。首次使用时校验，之后复用不可变文本。 */
public enum PromptTemplate {
    CHAT_SYSTEM("assistant-chat/v1/system.md", "today"),
    CHAT_WEEKEND("assistant-chat/v1/weekend.md", "endOfWeekend"),
    SCREENSHOT_SYSTEM("assistant-screenshot/v1/system.md", "today"),
    SCREENSHOT_USER("assistant-screenshot/v1/user.md"),
    IMPORT_SYSTEM("import-rules/v2/system.md"),
    IMPORT_USER("import-rules/v2/user.md", "inputJson"),
    NORMALIZATION_SYSTEM("normalization-rule-suggestion/v1/system.md"),
    NORMALIZATION_USER("normalization-rule-suggestion/v1/user.md", "inputJson"),
    OCR_SYSTEM("parse-order-image/v1/system.md"),
    OCR_USER("parse-order-image/v1/user.md"),
    IMPORT_FILE("mcp-tools/v1/import_file.md"),
    RECORD_PURCHASE("mcp-tools/v1/record_purchase.md"),
    SEARCH_PURCHASE_RECORDS("mcp-tools/v1/search_purchase_records.md"),
    GET_INVENTORY("mcp-tools/v1/get_inventory.md"),
    COMPARE_PRICE("mcp-tools/v1/compare_price.md"),
    GENERATE_REPORT("mcp-tools/v1/generate_report.md");

    private final String content;
    private final String placeholder;

    PromptTemplate(String file) {
        this(file, null);
    }

    PromptTemplate(String file, String variable) {
        String path = "prompts/" + file;
        try {
            content = new ClassPathResource(path).getContentAsString(StandardCharsets.UTF_8)
                    .replace("\r\n", "\n");
        } catch (IOException failure) {
            throw new IllegalStateException("无法读取提示词文件 " + path, failure);
        }
        placeholder = variable == null ? null : "{{" + variable + "}}";
        if (content.isBlank()) throw new IllegalStateException("提示词为空 " + path);
        if (placeholder != null && !content.contains(placeholder)) {
            throw new IllegalStateException(path + " 缺少 " + placeholder);
        }
        String literal = placeholder == null ? content : content.replace(placeholder, "");
        if (literal.contains("{{")) throw new IllegalStateException(path + " 含未知占位符");
    }

    public String text() {
        if (placeholder != null) throw new IllegalStateException(name() + " 需要填入 " + placeholder);
        return content;
    }

    public String render(Object value) {
        if (placeholder == null) throw new IllegalStateException(name() + " 无占位符");
        // 只替换原模板一次，输入中的占位符、美元符和反斜杠一律作为数据保留。
        return content.replace(placeholder, Objects.requireNonNull(value).toString());
    }
}
