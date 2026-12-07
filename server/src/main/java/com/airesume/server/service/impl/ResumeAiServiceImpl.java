package com.airesume.server.service.impl;

import static com.airesume.server.util.TextNormalizeUtil.trimToNull;

import com.airesume.server.service.PromptTemplates;
import com.airesume.server.common.constants.AiEngineConstants;
import com.airesume.server.common.constants.ResumeDiagnosisConstants;
import com.airesume.server.common.constants.UserAiConstants;
import com.airesume.server.common.exception.BusinessException;
import com.airesume.server.common.result.ResultCode;
import com.airesume.server.common.util.PublicHttpsUrlValidator;
import com.airesume.server.config.AiTokenLimitConfig;
import com.airesume.server.dto.ai.ResolvedAiConfig;
import com.airesume.server.dto.resume.ResumeJobMatchAnalyzeResponse;
import com.airesume.server.dto.resume.ResumePolishAiResult;
import com.airesume.server.entity.SysAiEngineConfig;
import com.airesume.server.service.AiCircuitBreaker;
import com.airesume.server.service.AiCredentialCrypto;
import com.airesume.server.service.ResumeAiService;
import com.airesume.server.service.SysAiEngineConfigService;
import com.airesume.server.service.SysPromptService;
import com.airesume.server.service.UserAiConfigResolver;
import com.airesume.server.util.AiInputCompressor;
import com.airesume.server.util.TokenEstimator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import io.netty.resolver.DefaultAddressResolverGroup;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.web.client.RestClient;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;
import reactor.netty.http.client.HttpClient;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.text.Normalizer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service("resumeAiService")
@Slf4j
@ConditionalOnProperty(name = "app.ai.mode", havingValue = "real")
public class ResumeAiServiceImpl implements ResumeAiService {

    private static final String RESUME_AI_BREAKER = "resume-ai";
    private static final BigDecimal STABLE_DIAGNOSIS_TEMPERATURE = BigDecimal.ZERO;

    private final RestClient restClient;
    private final String provider;
    private final String model;
    private final String configuredBaseUrl;
    private final String resolvedBaseUrl;
    private final String endpoint;
    private final SysPromptService sysPromptService;
    private final String thinkingMode;
    private final RestClient.Builder restClientBuilder;
    private final WebClient.Builder webClientBuilder;
    private final SysAiEngineConfigService sysAiEngineConfigService;
    private final ObjectMapper objectMapper;
    private final AiTokenLimitConfig tokenLimitConfig;
    private final AiCircuitBreaker aiCircuitBreaker;
    private final AiCredentialCrypto aiCredentialCrypto;
    private final UserAiConfigResolver userAiConfigResolver;
    private static final Pattern POLISHED_TEXT_PATTERN = Pattern.compile(
            "\"polishedResumeText\"\\s*:\\s*\"(.*?)\"\\s*,\\s*\"modificationNotes\"",
            Pattern.DOTALL);
    private static final Pattern MODIFICATION_NOTES_PATTERN = Pattern.compile(
            "\"modificationNotes\"\\s*:\\s*\\[(.*?)]",
            Pattern.DOTALL);
    private static final Pattern QUOTED_TEXT_PATTERN = Pattern.compile(
            "\"((?:\\\\.|[^\"\\\\])*)\"",
            Pattern.DOTALL);
    private static final List<String> POLISH_SECTION_TITLES = List.of(
            "个人信息", "教育背景", "实习经历", "工作经历", "项目经历", "专业技能", "校园经历", "荣誉证书", "个人评价");
    private static final List<String> RESUME_START_KEYS = List.of(
            "个人信息", "教育背景", "实习经历", "工作经历", "项目经历", "专业技能", "荣誉证书", "个人评价");
    private static final Pattern POLISH_SECTION_TITLE_PATTERN = Pattern.compile(
            "(个人信息|教育背景|实习经历|工作经历|项目经历|专业技能|校园经历|荣誉证书|个人评价)(?=[:：\\s]|$)");
    private static final Pattern TRAILING_METADATA_PATTERN = Pattern.compile(
            "\\s*(?:\\(String\\)|\\(LocalDateTime\\)|\\(Integer\\)|<==\\s*Updates:|仅基于简历\\(String\\)|\\[(?=\")|\\{(?=\"))",
            Pattern.CASE_INSENSITIVE);

    public ResumeAiServiceImpl(
            @Value("${app.ai.provider:doubao}") String provider,
            @Value("${app.ai.base-url:}") String configuredBaseUrl,
            @Value("${app.ai.model:}") String model,
            @Value("${app.ai.thinking-mode:none}") String thinkingMode,
            @Autowired SysPromptService sysPromptService,
            SysAiEngineConfigService sysAiEngineConfigService,
            ObjectMapper objectMapper,
            AiTokenLimitConfig tokenLimitConfig,
            RestClient.Builder restClientBuilder,
            WebClient.Builder webClientBuilder,
            AiCircuitBreaker aiCircuitBreaker,
            AiCredentialCrypto aiCredentialCrypto) {
        this(provider, configuredBaseUrl, model, thinkingMode, sysPromptService, sysAiEngineConfigService,
                objectMapper, tokenLimitConfig, restClientBuilder, webClientBuilder, aiCircuitBreaker,
                aiCredentialCrypto, null);
    }

    @Autowired
    public ResumeAiServiceImpl(
            @Value("${app.ai.provider:doubao}") String provider,
            @Value("${app.ai.base-url:}") String configuredBaseUrl,
            @Value("${app.ai.model:}") String model,
            @Value("${app.ai.thinking-mode:none}") String thinkingMode,
            @Autowired SysPromptService sysPromptService,
            SysAiEngineConfigService sysAiEngineConfigService,
            ObjectMapper objectMapper,
            AiTokenLimitConfig tokenLimitConfig,
            RestClient.Builder restClientBuilder,
            WebClient.Builder webClientBuilder,
            AiCircuitBreaker aiCircuitBreaker,
            AiCredentialCrypto aiCredentialCrypto,
            @Autowired(required = false) UserAiConfigResolver userAiConfigResolver) {
        this.provider = provider == null ? "doubao" : provider.toLowerCase();
        this.model = model;
        this.configuredBaseUrl = configuredBaseUrl;
        this.thinkingMode = thinkingMode;
        this.sysPromptService = sysPromptService;
        this.sysAiEngineConfigService = sysAiEngineConfigService;
        this.objectMapper = objectMapper;
        this.tokenLimitConfig = tokenLimitConfig;
        this.restClientBuilder = restClientBuilder;
        this.webClientBuilder = webClientBuilder;
        this.aiCircuitBreaker = aiCircuitBreaker;
        this.aiCredentialCrypto = aiCredentialCrypto;
        this.userAiConfigResolver = userAiConfigResolver;
        this.resolvedBaseUrl = resolveBaseUrlForStartup(this.provider, configuredBaseUrl);
        this.endpoint = getEndpoint();
        this.restClient = restClientBuilder
                .baseUrl(this.resolvedBaseUrl)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, "application/json")
                .build();
        String tag = platformLogTag(this.provider);
        log.info("============================================================");
        log.info("[{}] 简历诊断 AI 服务初始化", tag);
        log.info("============================================================");
        log.info("[{}] 配置的 baseUrl: {}", tag, configuredBaseUrl);
        log.info("[{}] 最终使用的 resolvedBaseUrl: {}", tag, this.resolvedBaseUrl);
        log.info("[{}] endpoint: {}", tag, this.endpoint);
        log.info("[{}] 完整请求地址: {}{}", tag, this.resolvedBaseUrl, this.endpoint);
        log.info("[{}] model: {}", tag, this.model);
        log.info("[{}] thinking-mode: {}", tag, this.thinkingMode);
        log.info("============================================================");
    }

    private boolean supportsThinking(String modelName) {
        if (modelName == null)
            return false;
        String lowerModel = modelName.toLowerCase();
        return lowerModel.contains("doubao-seed-2.0");
    }

    private Thinking buildThinkingConfig(String modelName, String thinkingModeConfig, String tag) {
        boolean modelSupportsThinking = supportsThinking(modelName);
        if ("none".equalsIgnoreCase(thinkingModeConfig)) {
            return null;
        }
        if (!modelSupportsThinking) {
            log.debug("[{}] 当前模型 {} 不支持 thinking 参数，已忽略配置: {}",
                    tag, modelName, thinkingModeConfig);
            return null;
        }
        if ("enabled".equalsIgnoreCase(thinkingModeConfig)) {
            return new Thinking("enabled");
        } else if ("disabled".equalsIgnoreCase(thinkingModeConfig)) {
            return new Thinking("disabled");
        }
        log.warn("[{}] 未知的 thinking-mode 配置: {}, 使用 none",
                tag, thinkingModeConfig);
        return null;
    }

    private String resolveBaseUrl(String provider, String configuredUrl) {
        return resolveBaseUrl(provider, configuredUrl, true);
    }

    private String resolveBaseUrlForStartup(String provider, String configuredUrl) {
        return resolveBaseUrl(provider, configuredUrl, false);
    }

    private String resolveBaseUrl(String provider, String configuredUrl, boolean resolveDns) {
        if (configuredUrl != null && !configuredUrl.isBlank()) {
            // 启动期不能依赖外部 DNS；真正发起 AI 调用前仍会执行完整 DNS 校验，防止 SSRF。
            String normalizedUrl = resolveDns
                    ? PublicHttpsUrlValidator.validate(configuredUrl, "基础地址不能为空")
                    : PublicHttpsUrlValidator.validateWithoutDnsResolution(configuredUrl, "基础地址不能为空");
            log.debug("使用用户配置的 baseUrl: {}", normalizedUrl);
            return normalizedUrl;
        }
        log.debug("用户未配置 baseUrl，使用默认值");
        return switch (provider) {
            case "doubao", "openai" -> "https://ark.cn-beijing.volces.com/api/v3";
            case "qwen" -> "https://dashscope.aliyuncs.com/compatible-mode/v1";
            case "ernie" -> "https://qianfan.baidubce.com/v2";
            case "deepseek" -> "https://api.deepseek.com";
            case "minimax" -> "https://api.minimax.chat/v1";
            case "mimo" -> "https://token-plan-cn.xiaomimimo.com/v1";
            default -> throw new IllegalArgumentException("未知的 AI 服务商: " + provider + "，请在管理端配置 base_url");
        };
    }

    @Override
    public String diagnose(String resumeText) {
        return diagnose(resumeText, null, false, false);
    }

    @Override
    public String diagnose(String resumeText, Long userId, boolean fallbackToPlatform, boolean requireUserCustom) {
        long startTime = System.currentTimeMillis();
        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig(userId, fallbackToPlatform, requireUserCustom);
        String tag = runtimeLogTag(runtimeConfig);
        logRuntimeRoute(tag, runtimeConfig, "resume-diagnosis");
        if (resumeText == null || resumeText.isBlank()) {
            throw new IllegalArgumentException("简历文本不能为空");
        }
        String apiKey = runtimeConfig.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请在管理端配置简历 AI 密钥，或设置环境变量 "
                    + getEnvKeyName(runtimeConfig.provider()) + " / API_KEY");
        }

        String compressedResume = compressResumeIfEnabled(resumeText, tag);
        try {
            DiagnosisPrompt primaryPrompt = buildDiagnosisPrompt(compressedResume, tag, false);
            String result = executeDiagnosisAttempt(runtimeConfig, apiKey, primaryPrompt, tag, 0);
            logDiagnosisSuccess(tag, startTime, primaryPrompt.version(), 0, result);
            return result;
        } catch (Exception primaryEx) {
            if (shouldRetryWithLeanPrompt(primaryEx)) {
                try {
                    DiagnosisPrompt retryPrompt = buildDiagnosisPrompt(compressedResume, tag, true);
                    String retryResult = executeDiagnosisAttempt(runtimeConfig, apiKey, retryPrompt, tag, 1);
                    logDiagnosisSuccess(tag, startTime, retryPrompt.version(), 1, retryResult);
                    return retryResult;
                } catch (Exception retryEx) {
                    logDiagnosisFailure(tag, startTime, "primary+retry", retryEx);
                    throwCustomAiFailureIfNeeded(runtimeConfig, retryEx);
                    throw new RuntimeException("AI 简历诊断失败: " + retryEx.getMessage(), retryEx);
                }
            }
            logDiagnosisFailure(tag, startTime, "primary", primaryEx);
            throwCustomAiFailureIfNeeded(runtimeConfig, primaryEx);
            throw new RuntimeException("AI 简历诊断失败: " + primaryEx.getMessage(), primaryEx);
        }
    }

    @Override
    public boolean supportsVisionExtraction() {
        return supportsVisionExtraction(null, false);
    }

    @Override
    public boolean supportsVisionExtraction(Long userId, boolean fallbackToPlatform) {
        return supportsVisionExtraction(userId, fallbackToPlatform, false);
    }

    @Override
    public boolean supportsVisionExtraction(Long userId, boolean fallbackToPlatform, boolean requireUserCustom) {
        RuntimeAiConfig userRuntimeConfig = resolveUserRuntimeConfig(userId, fallbackToPlatform, requireUserCustom);
        if (userRuntimeConfig != null) {
            return userRuntimeConfig.supportsMultimodal();
        }
        try {
            SysAiEngineConfig activeConfig = sysAiEngineConfigService
                    .getActiveByBusinessType(AiEngineConstants.BUSINESS_TYPE_RESUME);
            return activeConfig != null && Integer.valueOf(1).equals(activeConfig.getSupportsMultimodal());
        } catch (Exception e) {
            // 这里按保守策略处理，避免在配置不明时误走多模态。
            log.warn("读取简历多模态能力配置失败，默认按不支持处理: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public String extractTextFromImage(String imageDataUrl, String pageHint) {
        return extractTextFromImage(imageDataUrl, pageHint, null, false);
    }

    @Override
    public String extractTextFromImage(String imageDataUrl, String pageHint, Long userId, boolean fallbackToPlatform) {
        return extractTextFromImage(imageDataUrl, pageHint, userId, fallbackToPlatform, false);
    }

    @Override
    public String extractTextFromImage(String imageDataUrl, String pageHint, Long userId,
                                       boolean fallbackToPlatform, boolean requireUserCustom) {
        if (imageDataUrl == null || imageDataUrl.isBlank()) {
            throw new IllegalArgumentException("图片内容不能为空");
        }
        if (!supportsVisionExtraction(userId, fallbackToPlatform, requireUserCustom)) {
            throw new IllegalStateException("当前简历 AI 引擎未开启多模态识别能力");
        }

        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig(userId, fallbackToPlatform, requireUserCustom);
        String apiKey = runtimeConfig.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请先配置简历 AI 密钥");
        }

        RequestBody request = new RequestBody();
        request.model = runtimeConfig.model();
        request.messages = List.of(
                new Message("system", buildVisionExtractSystemPrompt()),
                Message.userWithImage(buildVisionExtractUserPrompt(pageHint), imageDataUrl));
        String tag = runtimeLogTag(runtimeConfig);
        logRuntimeRoute(tag, runtimeConfig, "resume-vision-extract");
        request.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);

        // 【视觉模型超时保障】多模态识别需要更长处理时间，最低 180 秒。
        int configuredTimeout = resolveReadTimeoutMs(runtimeConfig.timeoutMs(), 180_000);
        int readTimeout = Math.max(configuredTimeout, 180_000);
        if (configuredTimeout < 180_000) {
            log.info("视觉 API 超时从 {}ms 提升至 {}ms（多模态识别最低保障）", configuredTimeout, readTimeout);
        }
        RestClient runtimeRestClient = restClientBuilder
                .baseUrl(runtimeConfig.baseUrl())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .requestFactory(buildRequestFactory(readTimeout))
                .build();

        try {
            // 使用 exchange 获取完整响应，便于捕获非 JSON 格式的错误响应。
            org.springframework.http.ResponseEntity<String> responseEntity = aiCircuitBreaker.execute(RESUME_AI_BREAKER, () -> runtimeRestClient.post()
                    .uri(runtimeConfig.endpoint())
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(request)
                    .retrieve()
                    .onStatus(status -> status.is4xxClientError() || status.is5xxServerError(), (req, resp) -> {
                        String errorBody = "";
                        try {
                            errorBody = new String(resp.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                        } catch (Exception readEx) {
                            log.debug("读取 API 错误响应体失败: {}", readEx.getMessage());
                        }
                        throw new RuntimeException("API 返回 HTTP " + resp.getStatusCode().value() + ": " + errorBody);
                    })
                    .toEntity(String.class));
            ResponseBody response = tryReadResponseBody(responseEntity.getBody());
            if (response == null || response.choices == null || response.choices.isEmpty()) {
                throw new RuntimeException("多模态识别返回内容为空");
            }

            String result = normalizeVisionExtractedText(
                    extractResponseText(response.choices.get(0).message.content));
            if (result.isBlank()) {
                throw new RuntimeException("多模态识别返回内容为空");
            }
            return result;
        } catch (Exception e) {
            // 检查是否为超时异常（RestClient 会将 SocketTimeoutException 包装为 ResourceAccessException）
            boolean isTimeout = false;
            Throwable cause = e;
            while (cause != null) {
                if (cause instanceof java.net.SocketTimeoutException) {
                    isTimeout = true;
                    break;
                }
                cause = cause.getCause();
            }
            if (isTimeout) {
                throw new RuntimeException("多模态识别超时（" + readTimeout / 1000 + "秒），视觉模型处理大图片需要较长时间。"
                        + "建议在管理端增大引擎超时时间，或降低 OCR DPI 配置减小图片体积", e);
            }
            throwCustomAiFailureIfNeeded(runtimeConfig, e);
            throw new RuntimeException("多模态识别失败: " + e.getMessage(), e);
        }
    }

    @Override
    public String diagnoseJobMatch(String resumeText, String jdText) {
        return diagnoseJobMatch(resumeText, jdText, null, false);
    }

    @Override
    public String diagnoseJobMatch(String resumeText, String jdText, Long userId, boolean fallbackToPlatform) {
        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig(userId, fallbackToPlatform, false);
        String tag = runtimeLogTag(runtimeConfig);
        logRuntimeRoute(tag, runtimeConfig, "resume-job-match");
        if (resumeText == null || resumeText.isBlank()) {
            throw new IllegalArgumentException("简历文本不能为空");
        }
        if (jdText == null || jdText.isBlank()) {
            throw new IllegalArgumentException("岗位 JD 文本不能为空");
        }
        String apiKey = runtimeConfig.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请在管理端配置简历 AI 密钥，或设置环境变量 "
                    + getEnvKeyName(runtimeConfig.provider()) + " / API_KEY");
        }

        String systemPrompt = buildJobMatchSystemPrompt();
        String userPrompt = buildJobMatchUserPrompt(resumeText, jdText);

        int systemTokens = TokenEstimator.estimateTokens(systemPrompt);
        int userTokens = TokenEstimator.estimateTokens(userPrompt);
        log.info("[{}] JD 匹配分析调用, 预估token: {}(system:{}, user:{})",
                tag, systemTokens + userTokens, systemTokens, userTokens);

        RequestBody request = new RequestBody();
        request.model = runtimeConfig.model();
        request.messages = List.of(
                new Message("system", systemPrompt),
                new Message("user", userPrompt));
        request.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);
        try {
            log.info("[{}] JD 匹配分析请求, model: {}, 配置来源: {}",
                    tag, runtimeConfig.model(), runtimeConfig.source());
            RestClient.Builder builder = restClientBuilder
                    .baseUrl(runtimeConfig.baseUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, "application/json");
            // 【超时保障】默认 5 分钟，DB 配置值取较大者，确保大型思考模型有足够响应时间。
            int readTimeout = 300_000;
            if (runtimeConfig.timeoutMs() != null && runtimeConfig.timeoutMs() > 0) {
                readTimeout = Math.max(runtimeConfig.timeoutMs(), 300_000);
            }
            SimpleClientHttpRequestFactory customFactory = new SimpleClientHttpRequestFactory();
            customFactory.setConnectTimeout(10000);
            customFactory.setReadTimeout(readTimeout);
            builder = builder.requestFactory(customFactory);
            RestClient runtimeRestClient = builder.build();
            String responseText = aiCircuitBreaker.execute(
                    RESUME_AI_BREAKER,
                    () -> runtimeRestClient.post()
                            .uri(runtimeConfig.endpoint())
                            .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                            .accept(MediaType.APPLICATION_JSON)
                            .body(request)
                            .retrieve()
                            .body(String.class));
            ResponseBody response = tryReadResponseBody(responseText);
            if (response == null || response.choices == null || response.choices.isEmpty()) {
                throw new RuntimeException("AI 返回内容为空");
            }
            String result = extractResponseText(response.choices.get(0).message.content);
            log.info("[{}] JD 匹配分析成功, responseLength: {}",
                    tag, result == null ? 0 : result.length());
            return extractJsonFromResponse(result);
        } catch (Exception e) {
            log.error("[{}] JD 匹配分析失败", tag, e);
            throwCustomAiFailureIfNeeded(runtimeConfig, e);
            throw new RuntimeException("AI JD 匹配分析失败: " + e.getMessage(), e);
        }
    }

    private DiagnosisPrompt buildDiagnosisPrompt(String resumeText, String tag, boolean leanRetry) {
        String promptVersion = leanRetry ? "lean-retry-v1" : "primary-v3";
        String systemPrompt = leanRetry ? getLeanDiagnosisSystemPrompt() : resolvePrimaryDiagnosisSystemPrompt(tag);
        String finalResumeText = resumeText;
        String userPrompt = leanRetry
                ? buildLeanDiagnosisUserPrompt(finalResumeText)
                : buildPrimaryDiagnosisUserPrompt(finalResumeText);

        int systemTokens = TokenEstimator.estimateTokens(systemPrompt);
        int userTokens = TokenEstimator.estimateTokens(userPrompt);
        int totalTokens = systemTokens + userTokens;
        log.info("[{}] 简历诊断请求, promptVersion: {}, resumeLength: {}, estimatedTokens: {}(system:{}, user:{})",
                tag, promptVersion, finalResumeText.length(), totalTokens, systemTokens, userTokens);

        if (tokenLimitConfig.isTokenLimitEnabled()) {
            int maxTokens = tokenLimitConfig.getResumeDiagnosisMax();
            if (totalTokens > maxTokens) {
                int resumeMaxTokens = maxTokens - systemTokens - 500;
                finalResumeText = TokenEstimator.safeTruncate(finalResumeText, Math.max(500, resumeMaxTokens));
                userPrompt = leanRetry
                        ? buildLeanDiagnosisUserPrompt(finalResumeText)
                        : buildPrimaryDiagnosisUserPrompt(finalResumeText);
                userTokens = TokenEstimator.estimateTokens(userPrompt);
                totalTokens = systemTokens + userTokens;
                log.warn("[{}] 简历诊断 prompt 超出 token 限制，已截断简历文本, promptVersion: {}, maxTokens: {}, estimatedAfterTrim: {}",
                        tag, promptVersion, maxTokens, totalTokens);
            }
        }

        return new DiagnosisPrompt(promptVersion, systemPrompt, userPrompt, totalTokens);
    }

    private String executeDiagnosisAttempt(RuntimeAiConfig runtimeConfig, String apiKey, DiagnosisPrompt prompt,
            String tag, int retryCount) {
        try {
            return callDiagnosisStream(runtimeConfig, apiKey, prompt, tag, retryCount);
        } catch (Exception streamEx) {
            if (shouldFallbackToNonStream(streamEx)) {
                log.warn("[{}] 简历诊断流式调用失败，回退非流式, promptVersion: {}, retryCount: {}, error: {}",
                        tag, prompt.version(), retryCount, streamEx.getMessage());
                return callDiagnosisNonStream(runtimeConfig, apiKey, prompt, tag, retryCount);
            }
            throw streamEx;
        }
    }

    private String callDiagnosisStream(RuntimeAiConfig runtimeConfig, String apiKey, DiagnosisPrompt prompt,
            String tag, int retryCount) {
        // 【超时保障】默认 5 分钟，确保流式响应有足够时间
        int readTimeout = resolveReadTimeoutMs(runtimeConfig.timeoutMs(), 300_000);
        StreamRequestBody request = new StreamRequestBody(runtimeConfig.model(), List.of(
                new Message("system", prompt.systemPrompt()),
                new Message("user", prompt.userPrompt())), true);
        request.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);
        applyStableDiagnosisOptions(request);
        logDiagnosisRequest(tag, runtimeConfig, prompt.version(), retryCount, true, readTimeout, prompt.totalTokens());

        WebClient runtimeWebClient = webClientBuilder
                .baseUrl(runtimeConfig.baseUrl())
                .clientConnector(new ReactorClientHttpConnector(
                        HttpClient.create().resolver(DefaultAddressResolverGroup.INSTANCE)))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();

        Flux<String> rawLineFlux = aiCircuitBreaker.executeFlux(
                RESUME_AI_BREAKER,
                () -> runtimeWebClient.post()
                        .uri(runtimeConfig.endpoint())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .bodyValue(request)
                        .retrieve()
                        .bodyToFlux(String.class)
                        .timeout(Duration.ofMillis(readTimeout)));

        StringBuilder content = new StringBuilder();
        int lineNo = 0;
        long callStartTime = System.currentTimeMillis();
        boolean firstContentLogged = false;

        for (String rawLine : rawLineFlux.toIterable()) {
            lineNo++;
            if (rawLine == null || rawLine.isBlank() || rawLine.startsWith(":")) {
                continue;
            }

            String payload = rawLine.trim();
            if (payload.startsWith("data:")) {
                payload = payload.substring("data:".length()).trim();
            }
            if ("[DONE]".equals(payload)) {
                break;
            }
            if (!payload.startsWith("{")) {
                continue;
            }

            try {
                JsonNode root = objectMapper.readTree(payload);
                String chunk = extractDiagnosisStreamContent(root);
                if (chunk == null || chunk.isBlank()) {
                    continue;
                }
                if (!firstContentLogged) {
                    firstContentLogged = true;
                    log.info("[{}] 简历诊断流式首包到达, promptVersion: {}, retryCount: {}, lineNo: {}, elapsedMs: {}",
                            tag, prompt.version(), retryCount, lineNo, System.currentTimeMillis() - callStartTime);
                }
                content.append(chunk);
            } catch (Exception parseEx) {
                throw new DiagnosisStreamException("Stream payload parse failed", parseEx);
            }
        }

        String result = extractJsonFromResponse(content.toString());
        if (result == null || result.isBlank()) {
            throw new EmptyAiResponseException("AI 流式返回内容为空");
        }
        return result;
    }

    private String callDiagnosisNonStream(RuntimeAiConfig runtimeConfig, String apiKey, DiagnosisPrompt prompt,
            String tag, int retryCount) {
        // 【超时保障】默认 5 分钟，确保非流式响应有足够时间
        int readTimeout = resolveReadTimeoutMs(runtimeConfig.timeoutMs(), 300_000);
        RequestBody request = new RequestBody();
        request.model = runtimeConfig.model();
        request.messages = List.of(
                new Message("system", prompt.systemPrompt()),
                new Message("user", prompt.userPrompt()));
        request.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);
        applyStableDiagnosisOptions(request);
        logDiagnosisRequest(tag, runtimeConfig, prompt.version(), retryCount, false, readTimeout, prompt.totalTokens());

        RestClient runtimeRestClient = restClientBuilder
                .baseUrl(runtimeConfig.baseUrl())
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .requestFactory(buildRequestFactory(readTimeout))
                .build();

        String responseText = aiCircuitBreaker.execute(
                RESUME_AI_BREAKER,
                () -> runtimeRestClient.post()
                        .uri(runtimeConfig.endpoint())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .accept(MediaType.APPLICATION_JSON)
                        .body(request)
                        .retrieve()
                        .body(String.class));
        ResponseBody response = tryReadResponseBody(responseText);

        if (response == null || response.choices == null || response.choices.isEmpty()) {
            throw new EmptyAiResponseException("AI 非流式返回内容为空");
        }
        String result = extractJsonFromResponse(extractResponseText(response.choices.get(0).message.content));
        if (result == null || result.isBlank()) {
            throw new EmptyAiResponseException("AI 非流式返回内容为空");
        }
        return result;
    }

    private void applyStableDiagnosisOptions(RequestBody request) {
        // 简历诊断是评分任务，固定低随机性参数，避免同一份简历重复诊断时分数大幅漂移。
        request.temperature = STABLE_DIAGNOSIS_TEMPERATURE;
    }

    private String extractDiagnosisStreamContent(JsonNode root) {
        JsonNode choices = root.path("choices");
        if (!choices.isArray() || choices.isEmpty()) {
            return "";
        }
        JsonNode firstChoice = choices.get(0);
        JsonNode deltaContent = firstChoice.path("delta").path("content");
        if (deltaContent.isTextual()) {
            return deltaContent.asText("");
        }
        JsonNode messageContent = firstChoice.path("message").path("content");
        if (messageContent.isTextual()) {
            return messageContent.asText("");
        }
        return "";
    }

    private void logDiagnosisRequest(String tag, RuntimeAiConfig runtimeConfig, String promptVersion, int retryCount,
            boolean stream, int readTimeout, int estimatedTokens) {
        log.info("[{}] 简历诊断请求准备完成, promptVersion: {}, retryCount: {}, stream: {}, source: {}, baseUrl: {}, endpoint: {}, model: {}, configType: {}, estimatedTokens: {}",
                tag, promptVersion, retryCount, stream, runtimeConfig.source(), runtimeConfig.baseUrl(),
                runtimeConfig.endpoint(), runtimeConfig.model(), runtimeConfig.configType(), estimatedTokens);
        log.info("[{}] HTTP 超时配置: configuredTimeoutMs={}, effectiveReadTimeoutMs={}, connectTimeoutMs=10000, requestUrl: {}{}",
                tag, runtimeConfig.timeoutMs(), readTimeout, runtimeConfig.baseUrl(), runtimeConfig.endpoint());
    }

    private void logDiagnosisSuccess(String tag, long startTime, String promptVersion, int retryCount, String result) {
        long elapsed = System.currentTimeMillis() - startTime;
        long elapsedSec = elapsed / 1000;
        log.info("[{}] 简历诊断成功, promptVersion: {}, retryCount: {}, responseLength: {}, totalMs: {} ({}m {}s)",
                tag, promptVersion, retryCount, result == null ? 0 : result.length(), elapsed, elapsedSec / 60, elapsedSec % 60);
    }

    private void logDiagnosisFailure(String tag, long startTime, String stage, Exception exception) {
        long elapsed = System.currentTimeMillis() - startTime;
        long elapsedSec = elapsed / 1000;
        log.error("[{}] 简历诊断失败, stage: {}, totalMs: {} ({}m {}s)",
                tag, stage, elapsed, elapsedSec / 60, elapsedSec % 60, exception);
    }

    /**
     * 多模态识别只负责看图转文本，不返回诊断结论。
     */
    private String buildVisionExtractSystemPrompt() {
        return PromptTemplates.load("resume/vision-system");
    }

    /**
     * 给模型补充页码提示，便于在多页场景下稳定输出。
     */
    private String buildVisionExtractUserPrompt(String pageHint) {
        if (pageHint == null || pageHint.isBlank()) {
            return PromptTemplates.load("resume/vision-user");
        }
        return PromptTemplates.load("resume/vision-page-user").formatted(pageHint);
    }

    /**
     * 兼容 OpenAI 风格多模态返回：content 可能是字符串，也可能是内容块数组。
     */
    private String executeAiRequestForText(RestClient runtimeRestClient, String endpoint, String apiKey, RequestBody request)
            throws Exception {
        String rawText = aiCircuitBreaker.execute(
                RESUME_AI_BREAKER,
                () -> runtimeRestClient.post()
                        .uri(endpoint)
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .accept(MediaType.APPLICATION_JSON)
                        .body(request)
                        .retrieve()
                        .body(String.class));
        if (rawText == null || rawText.isBlank()) {
            throw new RuntimeException("AI 返回内容为空");
        }

        rawText = rawText.trim();
        ResponseBody response = tryReadResponseBody(rawText);
        if (response != null && response.choices != null && !response.choices.isEmpty()) {
            return extractResponseText(response.choices.get(0).message.content);
        }
        return rawText;
    }

    private ResponseBody tryReadResponseBody(String rawText) {
        try {
            return objectMapper.readValue(rawText, ResponseBody.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private String extractResponseText(Object content) {
        if (content == null) {
            return "";
        }
        if (content instanceof String text) {
            return text;
        }
        JsonNode contentNode = objectMapper.valueToTree(content);
        return extractResponseText(contentNode);
    }

    private String extractResponseText(JsonNode contentNode) {
        if (contentNode == null || contentNode.isNull()) {
            return "";
        }
        if (contentNode.isTextual()) {
            return contentNode.asText("");
        }
        if (contentNode.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode itemNode : contentNode) {
                String part = extractResponseText(itemNode);
                if (!part.isBlank()) {
                    parts.add(part);
                }
            }
            return String.join("\n", parts).trim();
        }
        if (contentNode.isObject()) {
            String directText = firstNonBlankField(contentNode, "text", "content", "value");
            if (!directText.isBlank()) {
                return directText;
            }
        }
        return contentNode.asText("");
    }

    /**
     * 模型偶尔会包裹代码块，这里统一去掉外围噪声。
     */
    private String normalizeVisionExtractedText(String rawText) {
        if (rawText == null) {
            return "";
        }
        String normalized = rawText.trim();
        if (normalized.startsWith("```text")) {
            normalized = normalized.substring(7).trim();
        } else if (normalized.startsWith("```")) {
            normalized = normalized.substring(3).trim();
        }
        if (normalized.endsWith("```")) {
            normalized = normalized.substring(0, normalized.length() - 3).trim();
        }
        return normalized;
    }

    private boolean shouldFallbackToNonStream(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof DiagnosisStreamException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private boolean shouldRetryWithLeanPrompt(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof EmptyAiResponseException) {
                return true;
            }
            if (current instanceof java.net.SocketTimeoutException) {
                return true;
            }
            String simpleName = current.getClass().getSimpleName();
            if ("WebClientRequestException".equals(simpleName)
                    || "ReadTimeoutException".equals(simpleName)
                    || "ConnectException".equals(simpleName)) {
                return true;
            }
            String message = current.getMessage();
            if (message != null) {
                String lowerMessage = message.toLowerCase(Locale.ROOT);
                if (lowerMessage.contains("timeout")
                        || lowerMessage.contains("connection reset")
                        || lowerMessage.contains("connection refused")
                        || lowerMessage.contains("premature close")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    static int resolveReadTimeoutMs(Integer configuredTimeoutMs, int defaultTimeoutMs) {
        return configuredTimeoutMs != null && configuredTimeoutMs > 0 ? configuredTimeoutMs : defaultTimeoutMs;
    }

    private SimpleClientHttpRequestFactory buildRequestFactory(int readTimeout) {
        SimpleClientHttpRequestFactory customFactory = new SimpleClientHttpRequestFactory();
        customFactory.setConnectTimeout(10000);
        customFactory.setReadTimeout(readTimeout);
        return customFactory;
    }

    private String getLeanDiagnosisSystemPrompt() {
        return PromptTemplates.load("resume/diagnosis-retry-system");
    }

    private String resolvePrimaryDiagnosisSystemPrompt(String tag) {
        String dbPrompt = sysPromptService.getActivePromptContent(ResumeDiagnosisConstants.SCENARIO_TYPE_RESUME);
        if (dbPrompt != null && !dbPrompt.isBlank()) {
            log.info("[{}] 使用数据库中的简历诊断 Prompt, length: {}", tag, dbPrompt.length());
            return dbPrompt;
        }
        return PromptTemplates.load("resume/diagnosis-system");
    }

    private String buildPrimaryDiagnosisUserPrompt(String resumeText) {
        return PromptTemplates.load("resume/diagnosis-user").replace("{resumeText}", resumeText);
    }

    private String buildLeanDiagnosisUserPrompt(String resumeText) {
        return PromptTemplates.load("resume/diagnosis-retry-user").replace("{resumeText}", resumeText);
    }

    private String buildJobMatchSystemPrompt() {
        return PromptTemplates.load("resume/job-match-system");
    }

    private String buildJobMatchUserPrompt(String resumeText, String jdText) {
        return PromptTemplates.load("resume/job-match-user").formatted(resumeText, jdText);
    }

    private String getEnvKeyName(String providerType) {
        String normalizedProvider = trimToNull(providerType);
        if (normalizedProvider == null) {
            normalizedProvider = "doubao";
        }
        normalizedProvider = normalizedProvider.toLowerCase(Locale.ROOT);
        return switch (normalizedProvider) {
            case "doubao" -> "DOUBAO_API_KEY";
            case "qwen" -> "DASHSCOPE_API_KEY";
            case "ernie" -> "ERNIE_API_KEY";
            case "deepseek" -> "DEEPSEEK_API_KEY";
            case "minimax" -> "MINIMAX_API_KEY";
            default -> "AI_API_KEY";
        };
    }

    private String resolveApiKey(String providerType) {
        String key = System.getenv(getEnvKeyName(providerType));
        if (key != null && !key.isBlank())
            return key;
        key = System.getenv("API_KEY");
        if (key != null && !key.isBlank())
            return key;
        key = System.getenv("AI_API_KEY");
        if (key != null && !key.isBlank())
            return key;
        return null;
    }

    private String getEndpoint() {
        return switch (provider) {
            case "ernie" -> "/chat/completions";
            default -> "/chat/completions";
        };
    }

    /**
     * 用户自定义 AI 统一按 OpenAI-compatible 协议调用，日志标签必须突出真实来源，
     * 避免把协议 provider=OPENAI 误读成实际调用 OpenAI 官方服务。
     */
    private String runtimeLogTag(RuntimeAiConfig runtimeConfig) {
        if (runtimeConfig != null
                && UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equalsIgnoreCase(runtimeConfig.source())) {
            return "USER_CUSTOM/openai-compatible";
        }
        if (runtimeConfig == null || runtimeConfig.provider() == null || runtimeConfig.provider().isBlank()) {
            return "UNKNOWN";
        }
        return platformLogTag(runtimeConfig.provider());
    }

    private String platformLogTag(String providerName) {
        String normalizedProvider = providerName == null ? "" : providerName.trim();
        if (normalizedProvider.isBlank()) {
            return "PLATFORM/UNKNOWN";
        }
        return "PLATFORM/" + normalizedProvider.toUpperCase(Locale.ROOT);
    }

    /**
     * 所有简历相关 AI 调用统一打印运行时路由，排查时以 source/baseUrl/model/configType 为准。
     */
    private void logRuntimeRoute(String tag, RuntimeAiConfig runtimeConfig, String stage) {
        log.info("[{}] AI 路由: stage={}, source={}, baseUrl={}, endpoint={}, model={}, configType={}",
                tag,
                stage,
                runtimeConfig.source(),
                runtimeConfig.baseUrl(),
                runtimeConfig.endpoint(),
                runtimeConfig.model(),
                runtimeConfig.configType());
    }

    private RuntimeAiConfig resolveRuntimeConfig(Long userId, boolean fallbackToPlatform, boolean requireUserCustom) {
        RuntimeAiConfig userRuntimeConfig = resolveUserRuntimeConfig(userId, fallbackToPlatform, requireUserCustom);
        if (userRuntimeConfig != null) {
            return userRuntimeConfig;
        }
        String fallbackProvider = trimToNull(provider);
        if (fallbackProvider == null) {
            fallbackProvider = "doubao";
        }
        fallbackProvider = fallbackProvider.toLowerCase(Locale.ROOT);
        String fallbackModel = trimToNull(model);
        String fallbackBaseUrl = resolveBaseUrl(fallbackProvider, configuredBaseUrl);
        String fallbackApiKey = resolveApiKey(fallbackProvider);
        String runtimeProvider = fallbackProvider;
        String runtimeModel = fallbackModel;
        String runtimeBaseUrl = fallbackBaseUrl;
        String runtimeApiKey = fallbackApiKey;
        String source = "application";
        Integer runtimeTimeoutMs = null;
        String runtimeThinkingMode = this.thinkingMode;
        SysAiEngineConfig activeConfig = null;
        try {
            activeConfig = sysAiEngineConfigService.getActiveByBusinessType(AiEngineConstants.BUSINESS_TYPE_RESUME);
        } catch (Exception e) {
            log.warn("读取简历业务激活 AI 配置失败，回退本地配置: {}", e.getMessage());
        }
        if (activeConfig != null) {
            String dbProvider = trimToNull(activeConfig.getProviderType());
            if (dbProvider != null) {
                runtimeProvider = dbProvider.toLowerCase(Locale.ROOT);
            }
            String dbModel = trimToNull(activeConfig.getModelName());
            if (dbModel != null) {
                runtimeModel = dbModel;
            }
            String dbBaseUrl = trimToNull(activeConfig.getBaseUrl());
            runtimeBaseUrl = resolveBaseUrl(runtimeProvider, dbBaseUrl != null ? dbBaseUrl : configuredBaseUrl);
            String dbApiKey = trimToNull(aiCredentialCrypto.decrypt(activeConfig.getApiKey()));
            if (dbApiKey != null) {
                runtimeApiKey = dbApiKey;
            } else {
                log.debug("数据库 apiKey 为空，使用本地兜底");
            }
            runtimeTimeoutMs = activeConfig.getTimeoutMs();
            // DB 思考模式优先，为空时沿用 YAML 注入值。
            String dbThinkingMode = trimToNull(activeConfig.getThinkingMode());
            if (dbThinkingMode != null) {
                runtimeThinkingMode = dbThinkingMode;
            }
            source = "db-active:" + activeConfig.getEngineCode();
        }
        if (runtimeModel == null) {
            runtimeModel = fallbackModel;
        }
        if (runtimeBaseUrl == null) {
            runtimeBaseUrl = fallbackBaseUrl;
        }
        if (runtimeApiKey == null || runtimeApiKey.isBlank()) {
            log.warn("[RESUME] runtimeApiKey 仍为空，尝试从环境变量兜底获取");
            runtimeApiKey = resolveApiKey(runtimeProvider);
        }
        if (runtimeApiKey == null || runtimeApiKey.isBlank()) {
            throw new IllegalStateException("简历 AI 密钥不可用：数据库和管理端均无有效配置。"
                    + "请在管理端激活 AI 引擎配置，或设置环境变量 " + getEnvKeyName(runtimeProvider));
        }
        return new RuntimeAiConfig(
                runtimeProvider,
                runtimeModel,
                runtimeBaseUrl,
                getEndpointByProvider(runtimeProvider),
                runtimeApiKey,
                source,
                runtimeTimeoutMs,
                runtimeThinkingMode,
                activeConfig != null && Integer.valueOf(1).equals(activeConfig.getSupportsMultimodal()),
                "platform");
    }

    private RuntimeAiConfig resolveUserRuntimeConfig(Long userId, boolean fallbackToPlatform, boolean requireUserCustom) {
        ResolvedAiConfig userConfig = userAiConfigResolver == null
                ? null
                : userAiConfigResolver.resolve(userId, AiEngineConstants.BUSINESS_TYPE_RESUME, fallbackToPlatform);
        if (userConfig == null) {
            if (requireUserCustom) {
                throw new BusinessException(ResultCode.CUSTOM_AI_CONFIG_INVALID, "用户自定义 AI 配置不可用");
            }
            return null;
        }
        // 用户自定义配置已在保存时完成公网 HTTPS 校验，这里直接构造运行时配置并跳过平台链路。
        return new RuntimeAiConfig(
                userConfig.getProvider(),
                userConfig.getModel(),
                userConfig.getBaseUrl(),
                getEndpointByProvider(userConfig.getProvider()),
                userConfig.getApiKey(),
                UserAiConstants.BILLING_SOURCE_USER_CUSTOM,
                null,
                "none",
                userConfig.isSupportsMultimodal(),
                trimToNull(userConfig.getConfigType()) == null
                        ? UserAiConstants.CONFIG_TYPE_RESUME
                        : trimToNull(userConfig.getConfigType()));
    }

    private String getEndpointByProvider(String providerType) {
        return switch (providerType) {
            case "ernie" -> "/chat/completions";
            default -> "/chat/completions";
        };
    }

    @Override
    public ResumePolishAiResult polishResume(String resumeText, String jdText,
            ResumeJobMatchAnalyzeResponse latestJobMatchAnalysis) {
        return polishResume(resumeText, jdText, latestJobMatchAnalysis, null, false);
    }

    @Override
    public ResumePolishAiResult polishResume(String resumeText, String jdText,
            ResumeJobMatchAnalyzeResponse latestJobMatchAnalysis, Long userId, boolean fallbackToPlatform) {
        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig(userId, fallbackToPlatform, false);
        String tag = runtimeLogTag(runtimeConfig);
        logRuntimeRoute(tag, runtimeConfig, "resume-polish");
        if (resumeText == null || resumeText.isBlank()) {
            throw new IllegalArgumentException("简历文本不能为空");
        }
        String apiKey = runtimeConfig.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("请先配置简历 AI 密钥");
        }
        // 润色优先保留原始简历结构，只在超限时再降级压缩，避免把时间/章节语义压坏。
        String preparedResume = resumeText;
        String preparedJd = (jdText != null && !jdText.isBlank())
                ? AiInputCompressor.toStructuredFormat(jdText, AiInputCompressor.ContentType.JD)
                : jdText;
        String systemPrompt = buildResumePolishSystemPrompt();
        String userPrompt = buildResumePolishUserPrompt(preparedResume, preparedJd, latestJobMatchAnalysis);

        // 【Token 优化】步骤2：预估输入 token 数
        int systemTokens = TokenEstimator.estimateTokens(systemPrompt);
        int userTokens = TokenEstimator.estimateTokens(userPrompt);
        int totalTokens = systemTokens + userTokens;
        log.info("[{}] AI 简历润色调用, 原始简历长度: {}, 压缩后: {}, JD长度: {}, 压缩后: {}, 预估token: {}(system:{}, user:{})",
                tag, resumeText.length(), preparedResume.length(),
                jdText == null ? 0 : jdText.length(),
                preparedJd == null ? 0 : preparedJd.length(),
                totalTokens, systemTokens, userTokens);

        // 超限时再逐级压缩，尽量先保留原始排版结构。
        if (tokenLimitConfig.isTokenLimitEnabled()) {
            int maxTokens = tokenLimitConfig.getPolishResumeMax();
            if (totalTokens > maxTokens) {
                log.warn("[{}] 简历润色 token 预估({})超过限制({})，开始降级压缩输入", tag, totalTokens, maxTokens);
                preparedResume = compressResumeIfEnabled(resumeText, tag);
                userPrompt = buildResumePolishUserPrompt(preparedResume, preparedJd, latestJobMatchAnalysis);
                userTokens = TokenEstimator.estimateTokens(userPrompt);
                totalTokens = systemTokens + userTokens;
                log.info("[{}] 压缩简历后预估token: {}(system:{}, user:{})", tag, totalTokens, systemTokens, userTokens);
            }
            if (totalTokens > maxTokens) {
                int resumeMaxTokens = maxTokens - systemTokens - 500;
                preparedResume = TokenEstimator.safeTruncate(preparedResume, Math.max(500, resumeMaxTokens));
                userPrompt = buildResumePolishUserPrompt(preparedResume, preparedJd, latestJobMatchAnalysis);
                userTokens = TokenEstimator.estimateTokens(userPrompt);
                totalTokens = systemTokens + userTokens;
                log.info("[{}] 截断后预估token: {}(system:{}, user:{})", tag, totalTokens, systemTokens, userTokens);
            }
        }
        RequestBody request = new RequestBody();
        request.model = runtimeConfig.model();
        request.messages = List.of(
                new Message("system", systemPrompt),
                new Message("user", userPrompt));
        request.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);
        try {
            RestClient.Builder builder = restClientBuilder
                    .baseUrl(runtimeConfig.baseUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, "application/json");
            // 【超时保障】默认 5 分钟，DB 配置值取较大者，确保大型思考模型有足够响应时间。
            int readTimeout = 300_000;
            if (runtimeConfig.timeoutMs() != null && runtimeConfig.timeoutMs() > 0) {
                readTimeout = Math.max(runtimeConfig.timeoutMs(), 300_000);
            }
            SimpleClientHttpRequestFactory customFactory = new SimpleClientHttpRequestFactory();
            customFactory.setConnectTimeout(10000);
            customFactory.setReadTimeout(readTimeout);
            builder = builder.requestFactory(customFactory);
            RestClient runtimeRestClient = builder.build();
            String responseText = executeAiRequestForText(runtimeRestClient, runtimeConfig.endpoint(), apiKey, request);
            String result = extractJsonFromResponse(responseText);
            return parseResumePolishAiResult(result);
        } catch (Exception e) {
            log.error("[{}] AI 简历润色失败", tag, e);
            throwCustomAiFailureIfNeeded(runtimeConfig, e);
            throw new RuntimeException("AI 简历润色失败: " + e.getMessage(), e);
        }
    }

    private String buildResumePolishSystemPrompt() {
        return PromptTemplates.load("resume/polish-system");
    }

    private String buildResumePolishUserPrompt(String resumeText, String jdText,
            ResumeJobMatchAnalyzeResponse latestJobMatchAnalysis) {
        StringBuilder builder = new StringBuilder();
        builder.append(PromptTemplates.load("resume/polish-user-intro"));
        builder.append("【原始简历】\n").append(resumeText).append("\n\n");

        if (jdText != null && !jdText.isBlank()) {
            builder.append("【目标岗位 JD】\n").append(jdText).append("\n\n");
        }

        if (latestJobMatchAnalysis != null) {
            builder.append("【最近一次岗位匹配分析】\n");
            builder.append("匹配度评分：").append(latestJobMatchAnalysis.getMatchScore()).append("\n");
            builder.append("已匹配关键词：").append(latestJobMatchAnalysis.getMatchedKeywords()).append("\n");
            List<String> filteredMissing = latestJobMatchAnalysis.getMissingKeywords() == null
                    ? List.of()
                    : latestJobMatchAnalysis.getMissingKeywords().stream()
                            .filter(kw -> kw != null && !kw.isBlank() && !kw.equalsIgnoreCase("JD"))
                            .toList();
            builder.append("缺失关键词：").append(filteredMissing).append("\n");
            builder.append("优化建议：").append(latestJobMatchAnalysis.getSuggestions()).append("\n\n");
        }

        builder.append(PromptTemplates.load("resume/polish-user-requirements"));
        return builder.toString();
    }

    private String extractJsonFromResponse(String raw) {
        if (raw == null)
            return raw;
        String trimmed = raw.trim();
        if (trimmed.startsWith("```json")) {
            trimmed = trimmed.substring(7);
        } else if (trimmed.startsWith("```")) {
            trimmed = trimmed.substring(3);
        }
        int lastBacktick = trimmed.lastIndexOf("```");
        if (lastBacktick > 0) {
            trimmed = trimmed.substring(0, lastBacktick);
        }
        return trimmed.trim();
    }

    private ResumePolishAiResult parseResumePolishAiResult(String rawJson) throws Exception {
        try {
            ResumePolishAiResult strictResult = objectMapper.readValue(rawJson, ResumePolishAiResult.class);
            if (isValidPolishResult(strictResult)) {
                return normalizePolishResult(strictResult);
            }
        } catch (Exception ex) {
            log.warn("AI 润色结果严格 JSON 解析失败，进入容错解析。rawPreview: {}",
                    buildRawPreview(rawJson), ex);
        }
        JsonNode rootNode = tryReadJsonNode(rawJson);
        if (rootNode != null) {
            ResumePolishAiResult jsonNodeResult = new ResumePolishAiResult();
            jsonNodeResult.setPolishedResumeText(readTextNode(rootNode, "polishedResumeText"));
            jsonNodeResult.setModificationNotes(readPrimaryModificationNotes(rootNode));
            if (isValidPolishResult(jsonNodeResult)) {
                return normalizePolishResult(jsonNodeResult);
            }
        }
        ResumePolishAiResult regexFallbackResult = new ResumePolishAiResult();
        regexFallbackResult.setPolishedResumeText(extractPolishedResumeText(rawJson));
        regexFallbackResult.setModificationNotes(extractModificationNotes(rawJson));
        if (isValidPolishResult(regexFallbackResult)) {
            return normalizePolishResult(regexFallbackResult);
        }
        throw new IllegalStateException("AI 润色结果解析失败，返回内容不是可用的结构化结果");
    }

    private ResumePolishAiResult normalizePolishResult(ResumePolishAiResult result) {
        ResumePolishAiResult normalized = new ResumePolishAiResult();
        normalized.setPolishedResumeText(sanitizePolishedResumeText(result.getPolishedResumeText()));
        normalized.setModificationNotes(normalizeModificationNotes(result.getModificationNotes(), normalized.getPolishedResumeText()));
        return normalized;
    }

    private List<String> readPrimaryModificationNotes(JsonNode rootNode) {
        List<String> notes = readTextListNode(rootNode, "modificationNotes");
        if (!notes.isEmpty()) {
            return notes;
        }
        notes = readTextListNode(rootNode, "notes");
        if (!notes.isEmpty()) {
            return notes;
        }
        notes = readTextListNode(rootNode, "suggestions");
        if (!notes.isEmpty()) {
            return notes;
        }
        notes = readTextListNode(rootNode, "reasons");
        if (!notes.isEmpty()) {
            return notes;
        }
        String summary = readTextNode(rootNode, "summary");
        return summary.isBlank() ? List.of() : List.of(summary);
    }

    private JsonNode tryReadJsonNode(String rawJson) {
        try {
            return objectMapper.readTree(rawJson);
        } catch (Exception ex) {
            return null;
        }
    }

    private String extractPolishedResumeText(String rawJson) {
        Matcher matcher = POLISHED_TEXT_PATTERN.matcher(rawJson);
        if (!matcher.find()) {
            return "";
        }
        return normalizePolishText(unescapeLooseJsonText(matcher.group(1)));
    }

    private List<String> extractModificationNotes(String rawJson) {
        Matcher matcher = MODIFICATION_NOTES_PATTERN.matcher(rawJson);
        if (!matcher.find()) {
            return List.of();
        }
        String notesBody = matcher.group(1).trim();
        if (notesBody.isEmpty()) {
            return List.of();
        }
        try {
            return objectMapper.readValue("[" + notesBody + "]", new TypeReference<List<String>>() {
            });
        } catch (Exception parseEx) {
            log.debug("JSON 解析 notes 失败，回退到正则提取: {}", parseEx.getMessage());
        }
        List<String> notes = new ArrayList<>();
        Matcher quotedTextMatcher = QUOTED_TEXT_PATTERN.matcher(notesBody);
        while (quotedTextMatcher.find()) {
            String item = normalizeSingleNote(unescapeLooseJsonText(quotedTextMatcher.group(1)));
            if (!item.isBlank()) {
                notes.add(item);
            }
        }
        if (!notes.isEmpty()) {
            return notes;
        }
        String normalizedNotesBody = notesBody
                .replace("\r\n", "\n")
                .replace('\r', '\n');
        String[] lines = normalizedNotesBody.split("\n");
        for (String line : lines) {
            String item = normalizeSingleNote(line);
            if (!item.isBlank()) {
                notes.add(item);
            }
        }
        return notes;
    }

    private String unescapeLooseJsonText(String text) {
        if (text == null) {
            return "";
        }
        return text
                .replace("\\r\\n", "\n")
                .replace("\\n", "\n")
                .replace("\\t", "\t")
                .replace("\\\"", "\"")
                .replace("\\\\", "\\");
    }

    private String normalizePolishText(String text) {
        return text == null ? "" : text.trim();
    }

    private String sanitizePolishedResumeText(String text) {
        if (text == null) {
            return "";
        }

        String sanitized = text.replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace("\uFEFF", "")
                .trim();
        sanitized = Normalizer.normalize(sanitized, Normalizer.Form.NFKC);

        if (sanitized.startsWith("```json")) {
            sanitized = sanitized.substring(7).trim();
        } else if (sanitized.startsWith("```")) {
            sanitized = sanitized.substring(3).trim();
        }
        if (sanitized.endsWith("```")) {
            sanitized = sanitized.substring(0, sanitized.length() - 3).trim();
        }

        sanitized = sanitized.replaceFirst("(?m)^AI润色简历\\s*$\\n?", "");
        sanitized = sanitized.replaceFirst("(?m)^个人简历\\s*$\\n?", "");
        sanitized = sanitized.replaceFirst("(?m)^求职简历\\s*$\\n?", "");
        sanitized = sanitized.replaceFirst("(?m)^简历\\s*$\\n?", "");
        sanitized = sanitized.replaceAll("(?m)^#{1,6}\\s*", "");
        sanitized = stripLeadingSummaryBlock(sanitized);
        sanitized = normalizeInlineSectionTitles(sanitized);
        sanitized = keepFirstResumeBody(sanitized);
        sanitized = stripTrailingPolishMetadata(sanitized);
        sanitized = sanitized.replaceAll("\n{3,}", "\n\n");
        return sanitized.trim();
    }

    private String stripLeadingSummaryBlock(String text) {
        List<String> keptLines = new ArrayList<>();
        boolean skipSummary = false;

        for (String rawLine : text.split("\n")) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }

            String cleanLine = stripTrailingMetadataFromLine(line);
            if (cleanLine.isBlank()) {
                continue;
            }

            if ("摘要".equals(cleanLine) || cleanLine.startsWith("摘要：") || cleanLine.startsWith("摘要:")) {
                skipSummary = true;
                continue;
            }

            if (skipSummary && isResumeSectionTitle(cleanLine)) {
                skipSummary = false;
            }

            if (skipSummary) {
                continue;
            }

            keptLines.add(cleanLine);
        }

        return String.join("\n", keptLines);
    }

    private String normalizeInlineSectionTitles(String text) {
        String normalized = text;
        for (String title : POLISH_SECTION_TITLES) {
            normalized = normalized.replaceAll("(?<!\\n)" + Pattern.quote(title) + "(?=[:：\\s])", "\n" + title);
            normalized = normalized.replaceAll(Pattern.quote(title) + "\\s*[：:]", title + "\n");
        }
        return normalized.replaceAll("\n{3,}", "\n\n").trim();
    }

    private String keepFirstResumeBody(String text) {
        List<String> keptLines = new ArrayList<>();
        List<String> seenSectionOrder = new ArrayList<>();
        boolean startedResumeBody = false;

        for (String rawLine : text.split("\n")) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty()) {
                if (!keptLines.isEmpty() && !keptLines.get(keptLines.size() - 1).isEmpty()) {
                    keptLines.add("");
                }
                continue;
            }

            String cleanLine = stripTrailingMetadataFromLine(line);
            if (cleanLine.isBlank()) {
                continue;
            }

            String sectionTitle = normalizeSectionTitle(cleanLine);
            if (!sectionTitle.isBlank()) {
                if (startedResumeBody && RESUME_START_KEYS.contains(sectionTitle) && seenSectionOrder.contains(sectionTitle)) {
                    break;
                }
                startedResumeBody = startedResumeBody || RESUME_START_KEYS.contains(sectionTitle);
                if (!seenSectionOrder.contains(sectionTitle)) {
                    seenSectionOrder.add(sectionTitle);
                }
                if (!keptLines.isEmpty() && !keptLines.get(keptLines.size() - 1).isEmpty()) {
                    keptLines.add("");
                }
                keptLines.add(sectionTitle);
                continue;
            }

            keptLines.add(cleanLine);
        }

        while (!keptLines.isEmpty() && keptLines.get(keptLines.size() - 1).isEmpty()) {
            keptLines.remove(keptLines.size() - 1);
        }

        return String.join("\n", keptLines);
    }

    private String stripTrailingPolishMetadata(String text) {
        List<String> keptLines = new ArrayList<>();

        for (String rawLine : text.split("\n")) {
            String line = rawLine == null ? "" : rawLine.trim();
            if (line.isEmpty()) {
                if (!keptLines.isEmpty() && !keptLines.get(keptLines.size() - 1).isEmpty()) {
                    keptLines.add("");
                }
                continue;
            }

            if (looksLikeTrailingResumeMetadata(line)) {
                break;
            }

            String cleanLine = stripTrailingMetadataFromLine(line);
            if (cleanLine.isBlank()) {
                continue;
            }
            keptLines.add(cleanLine);
        }

        while (!keptLines.isEmpty() && keptLines.get(keptLines.size() - 1).isEmpty()) {
            keptLines.remove(keptLines.size() - 1);
        }

        return String.join("\n", keptLines);
    }

    private String stripTrailingMetadataFromLine(String line) {
        if (line == null || line.isBlank()) {
            return "";
        }
        Matcher matcher = TRAILING_METADATA_PATTERN.matcher(line);
        if (!matcher.find()) {
            return line.trim();
        }
        return line.substring(0, matcher.start()).trim().replaceAll("[,，;；]+$", "").trim();
    }

    private boolean looksLikeTrailingResumeMetadata(String line) {
        String normalized = line == null ? "" : line.trim();
        if (normalized.isEmpty()) {
            return false;
        }
        return normalized.startsWith("[")
                || normalized.startsWith("{")
                || normalized.contains("仅基于简历(String)")
                || normalized.contains("(LocalDateTime)")
                || normalized.contains("(Integer)")
                || normalized.contains("(String),")
                || normalized.startsWith("<== Updates:");
    }

    private boolean isResumeSectionTitle(String line) {
        return !normalizeSectionTitle(line).isBlank();
    }

    private String normalizeSectionTitle(String line) {
        String normalized = line.replaceAll("^[\\[【(（]+", "")
                .replaceAll("[\\]】)）:：\\s]+$", "")
                .trim();

        if (normalized.equals("个人信息") || normalized.equals("基本信息")) {
            return "个人信息";
        }
        if (normalized.equals("教育背景") || normalized.equals("教育经历") || normalized.equals("学历背景")) {
            return "教育背景";
        }
        if (normalized.equals("实习经历") || normalized.equals("实习经验")) {
            return "实习经历";
        }
        if (normalized.equals("工作经历") || normalized.equals("工作经验") || normalized.equals("职业经历")) {
            return "工作经历";
        }
        if (normalized.equals("项目经历") || normalized.equals("项目经验") || normalized.equals("项目成果")) {
            return "项目经历";
        }
        if (normalized.equals("专业技能") || normalized.equals("专业能力") || normalized.equals("核心技能")
                || normalized.equals("技能清单") || normalized.equals("技能特长")) {
            return "专业技能";
        }
        if (normalized.equals("校园经历") || normalized.equals("校内经历") || normalized.equals("学生工作")
                || normalized.equals("社团经历")) {
            return "校园经历";
        }
        if (normalized.equals("荣誉证书") || normalized.equals("荣誉奖项") || normalized.equals("证书资质")
                || normalized.equals("技术资质") || normalized.equals("技能证书") || normalized.equals("获奖情况")) {
            return "荣誉证书";
        }
        if (normalized.equals("个人评价") || normalized.equals("自我评价") || normalized.equals("职业优势")
                || normalized.equals("个人优势") || normalized.equals("个人总结") || normalized.equals("专业能力总结")) {
            return "个人评价";
        }
        return "";
    }

    private List<String> normalizeModificationNotes(List<String> notes, String polishedResumeText) {
        List<String> normalized = new ArrayList<>();
        if (notes != null) {
            for (String note : notes) {
                String item = normalizeSingleNote(note);
                if (!item.isBlank()) {
                    normalized.add(item);
                }
            }
        }
        if (!normalized.isEmpty()) {
            return normalized;
        }
        if (polishedResumeText == null || polishedResumeText.isBlank()) {
            return List.of();
        }
        return List.of(
                "已保留原简历中的有效事实信息，并统一整理为更适合投递的结构。",
                "已清理占位说明、冗余表述和不稳定排版内容，减少模板渲染异常。",
                "已优先突出岗位相关经历、技能和结果表达，便于招聘方快速阅读。");
    }

    private String normalizeSingleNote(String note) {
        if (note == null) {
            return "";
        }
        return note.trim()
                .replaceFirst("^[\"'\\s]+", "")
                .replaceFirst("[\"'\\s]+$", "")
                .replaceFirst("^[0-9]+[.、:：\\-\\s]+", "")
                .replaceFirst("^[一二三四五六七八九十]+[、:：\\-\\s]+", "")
                .replaceFirst("^[-*•·\\s]+", "")
                .trim();
    }

    private String readTextNode(JsonNode rootNode, String fieldName) {
        JsonNode fieldNode = rootNode.get(fieldName);
        if (fieldNode == null || fieldNode.isNull()) {
            return "";
        }
        return normalizePolishText(convertNodeToReadableText(fieldNode));
    }

    private List<String> readTextListNode(JsonNode rootNode, String fieldName) {
        JsonNode fieldNode = rootNode.get(fieldName);
        if (fieldNode == null || fieldNode.isNull()) {
            return List.of();
        }
        if (fieldNode.isArray()) {
            List<String> values = new ArrayList<>();
            for (JsonNode itemNode : fieldNode) {
                String item = normalizeSingleNote(convertNodeToReadableText(itemNode));
                if (!item.isBlank()) {
                    values.add(item);
                }
            }
            return values;
        }
        String singleValue = normalizeSingleNote(convertNodeToReadableText(fieldNode));
        return singleValue.isBlank() ? List.of() : List.of(singleValue);
    }

    private String convertNodeToReadableText(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText("");
        }
        if (node.isNumber() || node.isBoolean()) {
            return node.asText("");
        }
        if (node.isArray()) {
            List<String> parts = new ArrayList<>();
            for (JsonNode itemNode : node) {
                String itemText = normalizeSingleNote(convertNodeToReadableText(itemNode));
                if (!itemText.isBlank()) {
                    parts.add(itemText);
                }
            }
            return String.join("\n", parts);
        }
        String preferredText = firstNonBlankField(node,
                "text", "content", "value", "desc", "description", "note", "summary", "reason");
        if (!preferredText.isBlank()) {
            return preferredText;
        }
        List<String> objectParts = new ArrayList<>();
        node.fields().forEachRemaining(entry -> {
            String valueText = normalizeSingleNote(convertNodeToReadableText(entry.getValue()));
            if (!valueText.isBlank()) {
                objectParts.add(valueText);
            }
        });
        if (!objectParts.isEmpty()) {
            return String.join("；", objectParts);
        }
        return node.toString();
    }

    private String firstNonBlankField(JsonNode node, String... fieldNames) {
        for (String fieldName : fieldNames) {
            JsonNode valueNode = node.get(fieldName);
            if (valueNode == null || valueNode.isNull()) {
                continue;
            }
            String valueText = normalizeSingleNote(convertNodeToReadableText(valueNode));
            if (!valueText.isBlank()) {
                return valueText;
            }
        }
        return "";
    }

    private boolean isValidPolishResult(ResumePolishAiResult result) {
        return result != null
                && result.getPolishedResumeText() != null
                && !result.getPolishedResumeText().isBlank();
    }

    private String buildRawPreview(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return "";
        }
        String preview = rawJson.replace("\r", "\\r").replace("\n", "\\n");
        return preview.length() > 300 ? preview.substring(0, 300) + "..." : preview;
    }

    /**
     * 根据配置决定是否压缩简历文本
     *
     * @param resumeText 原始简历文本
     * @param tag        日志标签（用于区分不同 AI 提供商）
     * @return 压缩后的简历文本（若压缩未启用则返回原文）
     *
     *         【逻辑说明】
     *         1. 若配置 compressionEnabled=false，直接返回原文（用于回滚或调试）
     *         2. 调用 AiInputCompressor 进行结构化压缩（去除空白、去重、章节优化）
     *         3. 记录压缩前后的字符数差异，便于监控压缩效果
     */
    private String compressResumeIfEnabled(String resumeText, String tag) {
        if (!tokenLimitConfig.isCompressionEnabled()) {
            return resumeText;
        }
        String compressed = AiInputCompressor.toStructuredFormat(resumeText, AiInputCompressor.ContentType.RESUME);
        int saved = resumeText.length() - compressed.length();
        if (saved > 0) {
            log.info("[{}] 简历文本已压缩，原始{}字符，压缩后{}字符，节省{}字符",
                    tag, resumeText.length(), compressed.length(), saved);
        }
        return compressed;
    }

    /**
     * 用户自定义 AI 失败必须显式返回 4090，前端据此展示“使用平台 AI”手动回退入口。
     */
    private void throwCustomAiFailureIfNeeded(RuntimeAiConfig runtimeConfig, Exception exception) {
        if (runtimeConfig != null && UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equals(runtimeConfig.source())) {
            String message = exception == null || exception.getMessage() == null
                    ? "自定义AI调用失败"
                    : "自定义AI调用失败: " + exception.getMessage();
            throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, message);
        }
    }

    private record RuntimeAiConfig(
            String provider,
            String model,
            String baseUrl,
            String endpoint,
            String apiKey,
            String source,
            Integer timeoutMs,
            String thinkingMode,
            boolean supportsMultimodal,
            String configType) {
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private static class RequestBody {
        public String model;
        public List<Message> messages;
        public Thinking thinking;
        public BigDecimal temperature;

        public RequestBody() {
        }
    }

    private static class StreamRequestBody extends RequestBody {
        public boolean stream;

        public StreamRequestBody(String model, List<Message> messages, boolean stream) {
            this.model = model;
            this.messages = messages;
            this.stream = stream;
        }
    }

    private static class Thinking {
        public String type;

        public Thinking(String type) {
            this.type = type;
        }
    }

    private static class Message {
        public String role;
        public Object content;

        public Message(String role, String content) {
            this.role = role;
            this.content = content;
        }

        public Message(String role, Object content) {
            this.role = role;
            this.content = content;
        }

        public static Message userWithImage(String prompt, String imageDataUrl) {
            return new Message("user", List.of(
                    ContentPart.text(prompt),
                    ContentPart.image(imageDataUrl)));
        }
    }

    private static class ContentPart {
        public String type;
        public String text;
        @JsonProperty("image_url")
        public ImageUrl imageUrl;

        public static ContentPart text(String text) {
            ContentPart part = new ContentPart();
            part.type = "text";
            part.text = text;
            return part;
        }

        public static ContentPart image(String imageDataUrl) {
            ContentPart part = new ContentPart();
            part.type = "image_url";
            part.imageUrl = new ImageUrl(imageDataUrl);
            return part;
        }
    }

    private static class ImageUrl {
        public String url;

        public ImageUrl(String url) {
            this.url = url;
        }
    }

    private static class ResponseBody {
        public List<Choice> choices;

        public static class Choice {
            public MessageContent message;

            public static class MessageContent {
                public Object content;
            }
        }
    }

    private record DiagnosisPrompt(
            String version,
            String systemPrompt,
            String userPrompt,
            int totalTokens) {
    }

    private static class DiagnosisStreamException extends RuntimeException {
        public DiagnosisStreamException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static class EmptyAiResponseException extends RuntimeException {
        public EmptyAiResponseException(String message) {
            super(message);
        }
    }
}
