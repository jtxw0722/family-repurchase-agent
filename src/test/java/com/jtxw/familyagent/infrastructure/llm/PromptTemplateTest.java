package com.jtxw.familyagent.infrastructure.llm;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PromptTemplateTest {
    @Test
    void rendersOnlyTheOriginalPlaceholderWithoutInterpretingInput() {
        String data = "{\"title\":\"{{today}} {{inputJson}} $1 \\\\ 15%\"}";
        assertThat(PromptTemplate.IMPORT_USER.render(data).strip()).isEqualTo(data);
        assertThat(PromptTemplate.NORMALIZATION_USER.render(data)).containsOnlyOnce(data);
        var today = LocalDate.of(2026, 12, 18);
        assertThat(PromptTemplate.CHAT_SYSTEM.render(today)).contains(today.toString()).doesNotContain("{{");
        assertThat(PromptTemplate.SCREENSHOT_SYSTEM.render(today)).contains(today.toString()).doesNotContain("{{");
        assertThat(PromptTemplate.CHAT_WEEKEND.render(today.plusDays(2))).contains("2026-12-20");
        assertThatThrownBy(PromptTemplate.CHAT_SYSTEM::text).isInstanceOf(IllegalStateException.class);
    }
}
