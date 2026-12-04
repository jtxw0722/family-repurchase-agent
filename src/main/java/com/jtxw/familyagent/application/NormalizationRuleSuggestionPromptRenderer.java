package com.jtxw.familyagent.application;

import com.jtxw.familyagent.infrastructure.llm.PromptTemplate;
import org.springframework.stereotype.Component;

/** 组装归一化规则建议场景的系统提示和输入。 */
@Component
public class NormalizationRuleSuggestionPromptRenderer {
    public String getSystemPrompt() {
        return PromptTemplate.NORMALIZATION_SYSTEM.text();
    }

    public String renderUserPrompt(String inputJson) {
        return PromptTemplate.NORMALIZATION_USER.render(inputJson);
    }
}
