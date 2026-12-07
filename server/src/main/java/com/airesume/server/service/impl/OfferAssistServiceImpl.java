package com.airesume.server.service.impl;

import com.airesume.server.service.PromptTemplates;
import com.airesume.server.common.constants.AiEngineConstants;
import com.airesume.server.common.constants.UserAiConstants;
import com.airesume.server.dto.offer.SalaryNegotiationSimulationRequest;
import com.airesume.server.dto.offer.SalaryNegotiationSimulationResponse;
import com.airesume.server.dto.offer.SalaryScriptRequest;
import com.airesume.server.dto.offer.SalaryScriptResponse;
import com.airesume.server.service.AiChatClient;
import com.airesume.server.service.OfferAssistService;
import com.airesume.server.service.UserAiConfigResolver;
import com.airesume.server.service.UserAiUsageLimitService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Offer 辅助服务实现。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OfferAssistServiceImpl implements OfferAssistService {

    private static final int OFFER_AI_TIMEOUT_MS = 180_000;

    private final AiChatClient aiChatClient;
    private final ObjectMapper objectMapper;
    private final UserAiConfigResolver userAiConfigResolver;
    private final UserAiUsageLimitService userAiUsageLimitService;

    /**
     * 薪资谈判模拟只基于用户输入生成建议，不接入实时薪资行情，避免给出伪市场数据。
     */
    @Override
    public SalaryNegotiationSimulationResponse simulateSalaryNegotiation(
            Long userId,
            SalaryNegotiationSimulationRequest request) {
        log.info("生成薪资谈判模拟, userId: {}, jobTitle: {}", userId, request.getJobTitle());
        String raw = callOfferAiWithUserBilling(userId, buildSimulationUserPrompt(request));
        return parseAiJson(raw, SalaryNegotiationSimulationResponse.class);
    }

    /**
     * 谈薪话术模板按固定字段输出，前端可以稳定渲染和复制。
     */
    @Override
    public SalaryScriptResponse generateSalaryScript(Long userId, SalaryScriptRequest request) {
        log.info("生成谈薪话术模板, userId: {}, jobTitle: {}", userId, request.getJobTitle());
        String raw = callOfferAiWithUserBilling(userId, buildScriptUserPrompt(request));
        return parseAiJson(raw, SalaryScriptResponse.class);
    }

    private String callOfferAiWithUserBilling(Long userId, String userPrompt) {
        boolean useCustomAi = userAiConfigResolver != null
                && userAiConfigResolver.resolve(userId, AiEngineConstants.BUSINESS_TYPE_INTERVIEW, false) != null;
        if (useCustomAi) {
            // Offer 辅助复用轻量聊天客户端的 interview/default 配置，命中自定义 AI 时纳入独立每日次数。
            userAiUsageLimitService.checkAndIncrement(userId, UserAiConstants.USAGE_TYPE_OFFER_ASSIST);
        }
        try {
            return aiChatClient.chat(buildSalarySystemPrompt(), userPrompt, OFFER_AI_TIMEOUT_MS, userId, false);
        } catch (RuntimeException e) {
            if (useCustomAi) {
                userAiUsageLimitService.rollback(userId, UserAiConstants.USAGE_TYPE_OFFER_ASSIST);
            }
            throw e;
        }
    }

    private String buildSalarySystemPrompt() {
        return PromptTemplates.load("offer/salary-system");
    }

    private String buildSimulationUserPrompt(SalaryNegotiationSimulationRequest request) {
        return PromptTemplates.load("offer/simulation-user").formatted(
                blankToDash(request.getCompanyName()),
                request.getJobTitle(),
                blankToDash(request.getExperienceYears()),
                blankToDash(request.getCurrentSalary()),
                request.getExpectedSalary(),
                blankToDash(request.getOfferSalary()),
                request.getCandidateBackground(),
                request.getHrMessage());
    }

    private String buildScriptUserPrompt(SalaryScriptRequest request) {
        return PromptTemplates.load("offer/script-user").formatted(
                blankToDash(request.getCompanyName()),
                request.getJobTitle(),
                blankToDash(request.getExperienceYears()),
                request.getCandidateBackground(),
                request.getExpectedSalary(),
                blankToDash(request.getOfferSalary()),
                request.getNegotiationGoal());
    }

    private <T> T parseAiJson(String raw, Class<T> targetType) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("Offer 辅助 AI 返回为空");
        }
        try {
            String json = raw.trim();
            if (json.startsWith("```")) {
                json = json.replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "").trim();
            }
            return objectMapper.readValue(json, targetType);
        } catch (Exception e) {
            throw new IllegalStateException("Offer 辅助 AI 返回格式错误", e);
        }
    }

    private String blankToDash(String value) {
        return value == null || value.isBlank() ? "未提供" : value.trim();
    }
}
