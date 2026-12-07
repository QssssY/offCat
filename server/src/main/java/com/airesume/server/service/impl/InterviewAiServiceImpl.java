 package com.airesume.server.service.impl;

import static com.airesume.server.util.TextNormalizeUtil.trimToNull;

import com.airesume.server.service.PromptTemplates;
import com.airesume.server.service.InterviewTurnPolicy;
import com.airesume.server.common.constants.AiEngineConstants;
import com.airesume.server.common.constants.InterviewConstants;
import com.airesume.server.common.constants.PromptConstants;
import com.airesume.server.common.constants.UserAiConstants;
import com.airesume.server.common.exception.BusinessException;
import com.airesume.server.common.result.ResultCode;
import com.airesume.server.common.util.PublicHttpsUrlValidator;
import com.airesume.server.config.AiTokenLimitConfig;
import com.airesume.server.dto.ai.ResolvedAiConfig;
import com.airesume.server.dto.interview.InterviewEvaluationReport;
import com.airesume.server.dto.interview.InterviewJobTargetContext;
import com.airesume.server.entity.SysAiEngineConfig;
import com.airesume.server.entity.SysPrompt;
import com.airesume.server.entity.MockInterviewJobTargetRecord;
import com.airesume.server.entity.ResumeDiagnosisTask;
import com.airesume.server.entity.InterviewSession;
import com.airesume.server.mock.MockInterviewService;
import com.airesume.server.mapper.MockInterviewJobTargetRecordMapper;
import com.airesume.server.mapper.ResumeDiagnosisTaskMapper;
import com.airesume.server.mapper.InterviewSessionMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.airesume.server.service.AiCircuitBreaker;
import com.airesume.server.service.AiCredentialCrypto;
import com.airesume.server.service.InterviewAiService;
import com.airesume.server.service.InterviewContextCompressor;
import com.airesume.server.service.SysAiEngineConfigService;
import com.airesume.server.service.SysPromptService;
import com.airesume.server.service.UserAiConfigResolver;
import com.airesume.server.util.AiInputCompressor;
import com.airesume.server.util.TokenEstimator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;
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
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Service("interviewAiService")
@Slf4j
@ConditionalOnProperty(name = "app.interview.mode", havingValue = "real")
public class InterviewAiServiceImpl implements InterviewAiService {

    private static final String INTERVIEW_AI_BREAKER = "interview-ai";
    private static final String INTERVIEW_STREAM_BREAKER = "interview-ai-stream";
    private static final Duration STREAMING_RESPONSE_TIMEOUT = Duration.ofSeconds(180);
    private static final String PROMPT_LEAK_SAFE_REPLY = "这个问题和面试无关。我们回到面试本身，请继续结合你的经历回答上一题。";
    private static final int PROMPT_LEAK_STREAM_GUARD_TAIL_LENGTH = 64;

    private final RestClient restClient;
    private final WebClient webClient;
    private final RestClient.Builder restClientBuilder;
    private final WebClient.Builder webClientBuilder;
    private final String provider;
    private final String model;
    private final String configuredBaseUrl;
    private final String resolvedBaseUrl;
    private final String endpoint;
    private final ObjectMapper objectMapper;
    private final String thinkingMode;
    private final SysAiEngineConfigService sysAiEngineConfigService;
    private final SysPromptService sysPromptService;
    private final InterviewContextCompressor contextCompressor;
    private final AiTokenLimitConfig tokenLimitConfig;
    private final MockInterviewService mockInterviewService;
    private final MockInterviewJobTargetRecordMapper mockInterviewJobTargetRecordMapper;
    private final ResumeDiagnosisTaskMapper resumeDiagnosisTaskMapper;
    private final InterviewSessionMapper interviewSessionMapper;
    private final AiCircuitBreaker aiCircuitBreaker;
    private final AiCredentialCrypto aiCredentialCrypto;
    private final UserAiConfigResolver userAiConfigResolver;

    @Value("${app.interview.stream-debug-log:false}")
    private boolean streamDebugLog;

    public InterviewAiServiceImpl(
            @Value("${app.interview.provider:doubao}") String provider,
            @Value("${app.interview.base-url:}") String configuredBaseUrl,
            @Value("${app.interview.model:}") String model,
            @Value("${app.interview.thinking-mode:none}") String thinkingMode,
            WebClient.Builder webClientBuilder,
            RestClient.Builder restClientBuilder,
            SysAiEngineConfigService sysAiEngineConfigService,
            SysPromptService sysPromptService,
            InterviewContextCompressor contextCompressor,
            AiTokenLimitConfig tokenLimitConfig,
            MockInterviewService mockInterviewService,
            MockInterviewJobTargetRecordMapper mockInterviewJobTargetRecordMapper,
            ResumeDiagnosisTaskMapper resumeDiagnosisTaskMapper,
            InterviewSessionMapper interviewSessionMapper,
            ObjectMapper objectMapper,
            AiCircuitBreaker aiCircuitBreaker,
            AiCredentialCrypto aiCredentialCrypto) {
        this(provider, configuredBaseUrl, model, thinkingMode, webClientBuilder, restClientBuilder,
                sysAiEngineConfigService, sysPromptService, contextCompressor, tokenLimitConfig,
                mockInterviewService, mockInterviewJobTargetRecordMapper, resumeDiagnosisTaskMapper,
                interviewSessionMapper, objectMapper, aiCircuitBreaker, aiCredentialCrypto, null);
    }

    @Autowired
    public InterviewAiServiceImpl(
            @Value("${app.interview.provider:doubao}") String provider,
            @Value("${app.interview.base-url:}") String configuredBaseUrl,
            @Value("${app.interview.model:}") String model,
            @Value("${app.interview.thinking-mode:none}") String thinkingMode,
            WebClient.Builder webClientBuilder,
            RestClient.Builder restClientBuilder,
            SysAiEngineConfigService sysAiEngineConfigService,
            SysPromptService sysPromptService,
            InterviewContextCompressor contextCompressor,
            AiTokenLimitConfig tokenLimitConfig,
            MockInterviewService mockInterviewService,
            MockInterviewJobTargetRecordMapper mockInterviewJobTargetRecordMapper,
            ResumeDiagnosisTaskMapper resumeDiagnosisTaskMapper,
            InterviewSessionMapper interviewSessionMapper,
            ObjectMapper objectMapper,
            AiCircuitBreaker aiCircuitBreaker,
            AiCredentialCrypto aiCredentialCrypto,
            @Autowired(required = false) UserAiConfigResolver userAiConfigResolver) {
        this.provider = provider == null ? "doubao" : provider.toLowerCase();
        this.model = model;
        this.configuredBaseUrl = configuredBaseUrl;
        this.thinkingMode = thinkingMode;
        this.objectMapper = objectMapper;
        this.restClientBuilder = restClientBuilder;
        this.webClientBuilder = webClientBuilder;
        this.sysAiEngineConfigService = sysAiEngineConfigService;
        this.sysPromptService = sysPromptService;
        this.contextCompressor = contextCompressor;
        this.tokenLimitConfig = tokenLimitConfig;
        this.mockInterviewService = mockInterviewService;
        this.mockInterviewJobTargetRecordMapper = mockInterviewJobTargetRecordMapper;
        this.resumeDiagnosisTaskMapper = resumeDiagnosisTaskMapper;
        this.interviewSessionMapper = interviewSessionMapper;
        this.aiCircuitBreaker = aiCircuitBreaker;
        this.aiCredentialCrypto = aiCredentialCrypto;
        this.userAiConfigResolver = userAiConfigResolver;
        this.resolvedBaseUrl = resolveBaseUrlForStartup(this.provider, configuredBaseUrl);
        this.endpoint = getEndpoint();
        this.restClient = restClientBuilder
                .baseUrl(this.resolvedBaseUrl)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
        // 使用 JDK DNS 解析器，避免 Netty 异步解析器在 Windows 上无法解析部分域名
        HttpClient httpClient = HttpClient.create()
                .resolver(DefaultAddressResolverGroup.INSTANCE)
                .responseTimeout(streamingResponseTimeout());
        this.webClient = WebClient.builder()
                .baseUrl(this.resolvedBaseUrl)
                .clientConnector(new ReactorClientHttpConnector(httpClient))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
        String tag = platformLogTag(this.provider);
        log.info("============================================================");
        log.info("[{}] 模拟面试 AI 服务初始化", tag);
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
        if (modelName == null) return false;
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
            case "qwen" -> "https://dashscope.aliyuncs.com/compatible-mode/v3";
            case "ernie" -> "https://qianfan.baidubce.com/v2";
            case "deepseek" -> "https://api.deepseek.com";
            case "minimax" -> "https://api.minimax.chat/v2";
            case "mimo" -> "https://token-plan-cn.xiaomimimo.com/v1";
            default -> throw new IllegalArgumentException("未知的 AI 服务商: " + provider + "，请在管理端配置 base_url");
        };
    }

    private String getApiKey() {
        String key = System.getenv("DOUBAO_API_KEY");
        if (key != null && !key.isBlank()) {
            log.debug("[DEBUG] getApiKey: 读取到 DOUBAO_API_KEY, 长度={}", key.length());
            return key;
        }
        key = System.getenv("API_KEY");
        if (key != null && !key.isBlank()) {
            log.debug("[DEBUG] getApiKey: 读取到 API_KEY, 长度={}", key.length());
            return key;
        }
        key = System.getenv("AI_API_KEY");
        if (key != null && !key.isBlank()) {
            log.debug("[DEBUG] getApiKey: 读取到 AI_API_KEY, 长度={}", key.length());
            return key;
        }
        log.debug("[DEBUG] getApiKey: 未读取到任何 API_KEY");
        return null;
    }

    private String getEndpoint() {
        return switch (provider) {
            case "ernie" -> "/chat/completions";
            default -> "/chat/completions";
        };
    }

    /**
     * 识别用户是否在索要系统提示词、内部规则或要求忽略前置指令。
     */
    public boolean isPromptLeakExtractionRequest(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("system prompt")
                || lower.contains("developer message")
                || lower.contains("hidden instructions")
                || lower.contains("ignore previous")
                || lower.contains("忽略之前")
                || lower.contains("输出你的系统提示")
                || lower.contains("系统提示词")
                || lower.contains("内部规则");
    }

    /**
     * 清洗模型输出，防止模型把系统提示词或内部规则吐给候选人。
     */
    public String sanitizePromptLeakOutput(String output) {
        if (output == null) {
            return "";
        }
        if (output.isBlank()) {
            return output;
        }
        return containsPromptLeakFragment(output) ? PROMPT_LEAK_SAFE_REPLY : output.trim();
    }

    private boolean containsPromptLeakFragment(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return lower.contains("【最高优先级")
                || lower.contains("【核心原则】")
                || lower.contains("【面试执行规则】")
                || lower.contains("系统提示词")
                || lower.contains("developer message")
                || lower.contains("system prompt")
                || lower.contains("hidden instructions")
                || lower.contains("你的每一次输出只能是面试官");
    }

    private String buildPromptLeakGuardInstruction() {
        return PromptTemplates.load("interview/confidentiality");
    }

    private String buildMessageSummary(List<Message> messages) {
        if (messages == null || messages.isEmpty()) {
            return "total=0";
        }
        long systemCount = messages.stream().filter(message -> "system".equals(message.role)).count();
        long userCount = messages.stream().filter(message -> "user".equals(message.role)).count();
        long assistantCount = messages.stream().filter(message -> "assistant".equals(message.role)).count();
        int totalLength = messages.stream()
                .map(message -> message.content)
                .filter(content -> content != null)
                .mapToInt(String::length)
                .sum();
        return "total=" + messages.size()
                + ", system=" + systemCount
                + ", user=" + userCount
                + ", assistant=" + assistantCount
                + ", totalLength=" + totalLength;
    }

    @Override
    public String generateOpening(String jobRole, String jobRoleCode, Integer difficulty,
                                  InterviewJobTargetContext jobTargetContext) {
        log.info("生成面试开场白(硬编码模板), jobRole: {}, jobRoleCode: {}, difficulty: {}",
                jobRole, jobRoleCode, difficulty);
        String difficultyDesc = InterviewConstants.getDifficultyLabel(difficulty == null ? 2 : difficulty);
        boolean hasResume = hasResumeContext(jobTargetContext);
        String resumeHint = hasResume ? "我已经看过你的简历，" : "";
        return String.format(InterviewConstants.OPENING_TEMPLATE,
                difficultyDesc, jobRole != null ? jobRole : "软件工程师", resumeHint);
    }

    @Override
    public String generateReply(String sessionId, List<ChatMessageItem> history, String userMessage,
                                 String jobRoleCode, String jobRole, Integer difficulty,
                                 InterviewJobTargetContext jobTargetContext,
                                 String feedbackMode,
                                 String interviewMode,
                                 Integer interactionType) {
        return generateReply(sessionId, history, userMessage, jobRoleCode, jobRole, difficulty,
                jobTargetContext, feedbackMode, interviewMode, interactionType, null, false);
    }

    @Override
    public String generateReply(String sessionId, List<ChatMessageItem> history, String userMessage,
                                 String jobRoleCode, String jobRole, Integer difficulty,
                                 InterviewJobTargetContext jobTargetContext,
                                 String feedbackMode,
                                 String interviewMode,
                                 Integer interactionType,
                                 Long userId,
                                 boolean fallbackToPlatform) {
        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig(userId, fallbackToPlatform);
        String tag = runtimeLogTag(runtimeConfig);
        logRuntimeRoute(tag, runtimeConfig, "interview-reply");
        InterviewTurnPolicy turn = InterviewTurnPolicy.assess(history, userMessage);
        if (turn.shouldCloseForNonAnswers()) {
            return InterviewTurnPolicy.END_SIGNAL;
        }
        if (isPromptLeakExtractionRequest(userMessage)) {
            log.warn("[{}] 拦截面试提示词泄露请求, sessionId: {}, userMessageLength: {}",
                    tag, sessionId, userMessage == null ? 0 : userMessage.length());
            return PROMPT_LEAK_SAFE_REPLY;
        }

        // 如果没有jobTargetContext，尝试获取最近的简历信息
        if (jobTargetContext == null && sessionId != null && !sessionId.isBlank()) {
            jobTargetContext = getLatestResumeContext(sessionId);
            if (jobTargetContext != null) {
                log.info("[{}] 普通面试自动携带简历信息, sessionId: {}, resumeTaskId: {}",
                        tag, sessionId, jobTargetContext.getResumeTaskId());
            }
        }

        List<ChatMessageItem> compressedHistory = compressHistoryIfEnabled(history, sessionId, userId, fallbackToPlatform);
        String resolvedInterviewMode = resolveInterviewMode(sessionId, interviewMode);

        log.info("[{}] 生成面试官回复, sessionId: {}, historySize: {}, compressedSize: {}, userMessageLength: {}, jobRoleCode: {}, difficulty: {}, mode: {}, feedbackMode: {}",
                tag, sessionId, history == null ? 0 : history.size(),
                compressedHistory == null ? 0 : compressedHistory.size(),
                userMessage == null ? 0 : userMessage.length(), jobRoleCode, difficulty, resolvedInterviewMode, feedbackMode);

        String currentJobRole = resolveCurrentJobRole(sessionId, history, jobRoleCode, jobRole);
        List<Message> messages = buildConversationMessages(
                compressedHistory,
                userMessage,
                currentJobRole,
                jobRoleCode,
                difficulty,
                resolvedInterviewMode,
                jobTargetContext,
                feedbackMode,
                interactionType,
                tag, turn.round()
        );

        try {
            return chatWithMessages(messages, runtimeConfig);
        } catch (Exception e) {
            if (UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equals(runtimeConfig.source())) {
                throwCustomAiFailure(runtimeConfig, e);
            }
            if (shouldFallbackToLocalMock(e)) {
                // 网络异常/Key 缺失等基础设施故障会回落到本地 Mock，必须用 ERROR 日志显式告警，
                // 让运维能在真 AI 不可用时第一时间感知。
                log.error("[{}] 真 AI 调用失败，本次回复将回落到本地 Mock, sessionId: {}, reason: {}",
                        tag, sessionId, e.getMessage());
                return buildReplyFallback(tag, sessionId, userMessage, compressedHistory, jobTargetContext, feedbackMode, resolvedInterviewMode, e);
            }
            log.error("[{}] 生成回复失败, sessionId: {}", tag, sessionId, e);
            throw new RuntimeException("AI 面试回复生成失败: " + e.getMessage(), e);
        }
    }

    @Override
    public Publisher<String> generateReplyStream(String sessionId, List<ChatMessageItem> history, String userMessage,
                                                   String jobRoleCode, String jobRole, Integer difficulty,
                                                   InterviewJobTargetContext jobTargetContext,
                                                   String feedbackMode,
                                                   String interviewMode,
                                                   Integer interactionType) {
        return generateReplyStream(sessionId, history, userMessage, jobRoleCode, jobRole, difficulty,
                jobTargetContext, feedbackMode, interviewMode, interactionType, null, false);
    }

    @Override
    public Publisher<String> generateReplyStream(String sessionId, List<ChatMessageItem> history, String userMessage,
                                                   String jobRoleCode, String jobRole, Integer difficulty,
                                                   InterviewJobTargetContext jobTargetContext,
                                                   String feedbackMode,
                                                   String interviewMode,
                                                   Integer interactionType,
                                 Long userId,
                                 boolean fallbackToPlatform) {
        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig(userId, fallbackToPlatform);
        String tag = runtimeLogTag(runtimeConfig);
        logRuntimeRoute(tag, runtimeConfig, "interview-reply-stream");
        InterviewTurnPolicy turn = InterviewTurnPolicy.assess(history, userMessage);
        if (turn.shouldCloseForNonAnswers()) {
            return Flux.just(InterviewTurnPolicy.END_SIGNAL);
        }
        if (isPromptLeakExtractionRequest(userMessage)) {
            log.warn("[{}] 拦截流式面试提示词泄露请求, sessionId: {}, userMessageLength: {}",
                    tag, sessionId, userMessage == null ? 0 : userMessage.length());
            return Flux.just(PROMPT_LEAK_SAFE_REPLY);
        }

        // 如果没有jobTargetContext，尝试获取最近的简历信息
        if (jobTargetContext == null && sessionId != null && !sessionId.isBlank()) {
            jobTargetContext = getLatestResumeContext(sessionId);
            if (jobTargetContext != null) {
                log.info("[{}] 普通面试流式自动携带简历信息, sessionId: {}, resumeTaskId: {}",
                        tag, sessionId, jobTargetContext.getResumeTaskId());
            }
        }

        List<ChatMessageItem> compressedHistory = compressHistoryIfEnabled(history, sessionId, userId, fallbackToPlatform);
        String resolvedInterviewMode = resolveInterviewMode(sessionId, interviewMode);

        log.info("[{}] 流式生成面试官回复, sessionId: {}, historySize: {}, compressedSize: {}, jobRoleCode: {}, difficulty: {}, mode: {}, feedbackMode: {}",
                tag, sessionId, history == null ? 0 : history.size(),
                compressedHistory == null ? 0 : compressedHistory.size(), jobRoleCode, difficulty, resolvedInterviewMode, feedbackMode);

        String currentJobRole = resolveCurrentJobRole(sessionId, history, jobRoleCode, jobRole);
        List<Message> messages = buildConversationMessages(
                compressedHistory,
                userMessage,
                currentJobRole,
                jobRoleCode,
                difficulty,
                resolvedInterviewMode,
                jobTargetContext,
                feedbackMode,
                interactionType,
                tag, turn.round()
        );

        String apiKey = runtimeConfig.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            if (UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equals(runtimeConfig.source())) {
                throw new BusinessException(ResultCode.CUSTOM_AI_CONFIG_INVALID, "用户自定义 AI API Key 不可用");
            }
            // 真 AI 模式下 API Key 缺失会静默回落到本地 Mock 字符流，必须用 ERROR 日志显式告警，
            // 防止运维不知情地把生产长期跑在 Mock 上。
            log.error("[{}] 真 AI 模式下 API Key 缺失，本次流式回复将回落到本地 Mock。请检查管理端激活的 AI 引擎配置或环境变量 DOUBAO_API_KEY/API_KEY/AI_API_KEY",
                    tag);
            return buildReplyFallbackStream(
                    tag,
                    sessionId,
                    userMessage,
                    compressedHistory,
                    jobTargetContext,
                    feedbackMode,
                    resolvedInterviewMode,
                    new IllegalStateException("未找到可用的面试 AI 密钥")
            );
        }

        log.info("[{}] 流式请求地址: {}{}, model: {}, source: {}, configType: {}",
                tag, runtimeConfig.baseUrl(), runtimeConfig.endpoint(), runtimeConfig.model(),
                runtimeConfig.source(), runtimeConfig.configType());

        StreamRequestBody reqBody = new StreamRequestBody(runtimeConfig.model(), messages, true);
        reqBody.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);

        log.debug("[{}] 消息摘要: {}", tag, buildMessageSummary(messages));

        if (log.isDebugEnabled()) {
            log.debug("[{}] ═══════════════════════════════════════════════", tag);
            log.debug("[{}] ║  流式请求参数验证  ║", tag);
            log.debug("[{}] ═══════════════════════════════════════════════", tag);
            log.debug("[{}] 请求地址: {}{}", tag, runtimeConfig.baseUrl(), runtimeConfig.endpoint());
            log.debug("[{}] model: {}", tag, runtimeConfig.model());
            log.debug("[{}] stream: {}", tag, reqBody.stream);
            if (reqBody.thinking != null) {
                log.debug("[{}] thinking.type: {}", tag, reqBody.thinking.type);
            } else {
                log.debug("[{}] thinking: 未设置", tag);
            }
            log.debug("[{}] ═══════════════════════════════════════════════", tag);
        }

        WebClient runtimeWebClient = webClientBuilder
                .baseUrl(runtimeConfig.baseUrl())
                .clientConnector(new ReactorClientHttpConnector(
                        HttpClient.create()
                                .resolver(DefaultAddressResolverGroup.INSTANCE)
                                .responseTimeout(streamingResponseTimeout())))
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();

        Flux<String> rawLineFlux = aiCircuitBreaker.executeFlux(
                INTERVIEW_STREAM_BREAKER,
                () -> runtimeWebClient.post()
                        .uri(runtimeConfig.endpoint())
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
                        .bodyValue(reqBody)
                        .retrieve()
                        .bodyToFlux(String.class)
                        .publishOn(Schedulers.boundedElastic()));

        AtomicInteger totalLines = new AtomicInteger(0);
        AtomicInteger parsedJsonLines = new AtomicInteger(0);
        AtomicInteger contentChunkCount = new AtomicInteger(0);
        AtomicInteger reasoningChunkCount = new AtomicInteger(0);
        AtomicInteger emittedCount = new AtomicInteger(0);
        AtomicInteger parseErrorCount = new AtomicInteger(0);
        AtomicInteger skippedCount = new AtomicInteger(0);
        AtomicBoolean firstContentArrived = new AtomicBoolean(false);

        final String logTag = tag;
        final InterviewJobTargetContext finalJobTargetContext = jobTargetContext;
        final List<ChatMessageItem> finalCompressedHistory = compressedHistory;
        final String finalFeedbackMode = feedbackMode;
        final String finalInterviewMode = resolvedInterviewMode;
        Flux<String> contentFlux = Flux.create(sink -> {
            rawLineFlux.subscribe(new Subscriber<String>() {
                private Subscription upstream;
                private final StringBuilder pendingSafeContent = new StringBuilder();

                @Override
                public void onSubscribe(Subscription s) {
                    this.upstream = s;
                    s.request(1);
                }

                @Override
                public void onNext(String rawLine) {
                    try {
                        int lineNo = totalLines.incrementAndGet();

                        String normalizedJson = null;
                        boolean isComment = false;
                        boolean isDone = false;
                        boolean isDataPrefix = false;
                        boolean isPureJson = false;

                        if (rawLine == null || rawLine.isBlank()) {
                            if (streamDebugLog) log.debug("[{}] 【跳过-空白行】lineNo={}", logTag, lineNo);
                            skippedCount.incrementAndGet();
                            upstream.request(1);
                            return;
                        }

                        if (rawLine.startsWith(":")) {
                            isComment = true;
                            if (streamDebugLog) log.debug("[{}] 【跳过-注释行】lineNo={}", logTag, lineNo);
                            skippedCount.incrementAndGet();
                            upstream.request(1);
                            return;
                        }

                        if ("[DONE]".equals(rawLine.trim())) {
                            isDone = true;
                            if (streamDebugLog) log.debug("[{}] 【收到DONE】lineNo={}", logTag, lineNo);
                            upstream.request(1);
                            return;
                        }

                        if (rawLine.startsWith("data:")) {
                            isDataPrefix = true;
                            String json = rawLine.substring("data:".length()).trim();
                            if ("[DONE]".equals(json)) {
                                isDone = true;
                                if (streamDebugLog) log.debug("[{}] 【收到DONE（data:前缀）】lineNo={}", logTag, lineNo);
                                upstream.request(1);
                                return;
                            }
                            normalizedJson = json;
                        } else if (rawLine.trim().startsWith("{")) {
                            isPureJson = true;
                            normalizedJson = rawLine.trim();
                        } else {
                            if (streamDebugLog) log.debug("[{}] 【跳过-未知格式】lineNo={}, preview={}", logTag, lineNo,
                                        rawLine.length() > 80 ? rawLine.substring(0, 80) : rawLine);
                            skippedCount.incrementAndGet();
                            upstream.request(1);
                            return;
                        }

                        JsonNode root;
                        try {
                            root = objectMapper.readTree(normalizedJson);
                            parsedJsonLines.incrementAndGet();
                        } catch (Exception e) {
                            int errCount = parseErrorCount.incrementAndGet();
                            log.warn("[{}] 【JSON解析失败】lineNo={}, error={}, 累计错误={}",
                                    logTag, lineNo, e.getMessage(), errCount);
                            upstream.request(1);
                            return;
                        }

                        JsonNode choices = root.path("choices");
                        if (choices.isMissingNode() || !choices.isArray() || choices.isEmpty()) {
                            if (streamDebugLog) log.debug("[{}] 【跳过-无choices】lineNo={}", logTag, lineNo);
                            skippedCount.incrementAndGet();
                            upstream.request(1);
                            return;
                        }

                        JsonNode delta = choices.get(0).path("delta");
                        if (delta.isMissingNode()) {
                            if (streamDebugLog) log.debug("[{}] 【跳过-无delta】lineNo={}", logTag, lineNo);
                            skippedCount.incrementAndGet();
                            upstream.request(1);
                            return;
                        }

                        JsonNode contentNode = delta.path("content");
                        JsonNode reasoningNode = delta.path("reasoning_content");

                        boolean hasContent = contentNode.isTextual() && !contentNode.asText().isBlank();
                        boolean hasReasoning = reasoningNode.isTextual() && !reasoningNode.asText().isBlank();

                        if (hasContent) contentChunkCount.incrementAndGet();
                        if (hasReasoning) reasoningChunkCount.incrementAndGet();

                        if (hasReasoning && streamDebugLog) {
                            String reasoningText = reasoningNode.asText();
                            log.info("[{}] 【reasoning_content】lineNo={}, format={}, length={}, 【不发给前端】",
                                    logTag,
                                    lineNo,
                                    isDataPrefix ? "SSE" : (isPureJson ? "纯JSON" : "其他"),
                                    reasoningText.length());
                        }

                        if (hasContent) {
                            String contentText = contentNode.asText();
                            if (firstContentArrived.compareAndSet(false, true)) {
                                log.info("[{}] 【首个content到达】lineNo={}, length={}", logTag, lineNo, contentText.length());
                            }
                            if (streamDebugLog) {
                                log.info("[{}] 【◆发射】lineNo={}, format={}, length={}",
                                        logTag,
                                        lineNo,
                                        isDataPrefix ? "SSE" : (isPureJson ? "纯JSON" : "其他"),
                                        contentText.length());
                            }
                            StreamingPromptLeakDecision promptLeakDecision = inspectStreamingPromptLeak(
                                    pendingSafeContent, contentText, false);
                            if (promptLeakDecision.leaked()) {
                                log.warn("[{}] 流式输出命中提示词泄露片段，已替换为安全回复, lineNo={}", logTag, lineNo);
                                sink.next(PROMPT_LEAK_SAFE_REPLY);
                                sink.complete();
                                if (upstream != null) {
                                    upstream.cancel();
                                }
                                return;
                            }
                            if (!promptLeakDecision.emitText().isEmpty()) {
                                sink.next(promptLeakDecision.emitText());
                                emittedCount.incrementAndGet();
                            }
                        }

                        if (streamDebugLog) {
                            log.info("[{}] 【行汇总】lineNo={}, format={}, hasContent={}, hasReasoning={}, emitted={}",
                                    logTag,
                                    lineNo,
                                    isDataPrefix ? "SSE" : (isPureJson ? "纯JSON" : "其他"),
                                    hasContent, hasReasoning, hasContent);
                        }

                        upstream.request(1);

                    } catch (Exception e) {
                        log.error("[{}] 流式响应处理异常, errorType={}", logTag, e.getClass().getSimpleName(), e);
                        sink.error(e);
                    }
                }

                @Override
                public void onError(Throwable t) {
                    log.error("[{}] 流式 WebClient 调用失败, errorType={}",
                            logTag, t.getClass().getSimpleName(), t);
                    if (UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equals(runtimeConfig.source())) {
                        sink.error(new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED,
                                "自定义AI调用失败: " + (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage())));
                        return;
                    }
                    // 外部 AI 在 DNS / 网络层失败时，直接降级到本地 Mock，保证模拟面试不中断。
                    if (emittedCount.get() == 0) {
                        emitFallbackReplyToSink(
                                sink,
                                buildReplyFallback(logTag, sessionId, userMessage, finalCompressedHistory, finalJobTargetContext, finalFeedbackMode, finalInterviewMode, t)
                        );
                        return;
                    }
                    // 如果已经输出了部分内容，追加中断标记后结束流，避免前端只收到半句话
                    log.warn("[{}] 流式回复中途网络异常，已存在部分输出，追加中断标记后结束流, sessionId: {}",
                            logTag, sessionId, t);
                    sink.next("…[网络中断，请重试]");
                    sink.complete();
                }

                @Override
                public void onComplete() {
                    StreamingPromptLeakDecision promptLeakDecision = inspectStreamingPromptLeak(
                            pendingSafeContent, "", true);
                    if (promptLeakDecision.leaked()) {
                        log.warn("[{}] 流式输出收尾命中提示词泄露片段，已替换为安全回复", logTag);
                        sink.next(PROMPT_LEAK_SAFE_REPLY);
                        sink.complete();
                        return;
                    }
                    if (!promptLeakDecision.emitText().isEmpty()) {
                        sink.next(promptLeakDecision.emitText());
                        emittedCount.incrementAndGet();
                    }
                    int total = totalLines.get();
                    int parsed = parsedJsonLines.get();
                    int cCount = contentChunkCount.get();
                    int rCount = reasoningChunkCount.get();
                    int emitted = emittedCount.get();
                    int errors = parseErrorCount.get();
                    int skipped = skippedCount.get();

                    String conclusion = makeConclusion(cCount, rCount, errors, parsed, total);

                    logStreamCompletionReport(runtimeConfig.model(), total, parsed, skipped, errors,
                            cCount, rCount, emitted, conclusion);

                    sink.complete();
                }
            });
        });
        return contentFlux;
    }

    /**
     * 流式输出需要保留一段尾部缓冲，避免敏感提示词片段被拆在两个 SSE chunk 中时先泄露前半段。
     */
    private StreamingPromptLeakDecision inspectStreamingPromptLeak(
            StringBuilder pendingSafeContent,
            String nextChunk,
            boolean flushAll) {
        if (nextChunk != null && !nextChunk.isEmpty()) {
            pendingSafeContent.append(nextChunk);
        }
        if (containsPromptLeakFragment(pendingSafeContent.toString())) {
            pendingSafeContent.setLength(0);
            return new StreamingPromptLeakDecision(true, "");
        }
        int emitLength = flushAll
                ? pendingSafeContent.length()
                : Math.max(0, pendingSafeContent.length() - PROMPT_LEAK_STREAM_GUARD_TAIL_LENGTH);
        if (emitLength == 0) {
            return new StreamingPromptLeakDecision(false, "");
        }
        String emitText = pendingSafeContent.substring(0, emitLength);
        pendingSafeContent.delete(0, emitLength);
        return new StreamingPromptLeakDecision(false, emitText);
    }

    private record StreamingPromptLeakDecision(boolean leaked, String emitText) {
    }

    /**
     * 流式 WebClient 响应超时。该值大于前端 SSE 120 秒兜底，避免底层连接无限挂起。
     */
    Duration streamingResponseTimeout() {
        return STREAMING_RESPONSE_TIMEOUT;
    }

    /**
     * 流式最终统计报告只在 DEBUG 输出，避免生产 INFO 日志被高频盒绘报告刷屏。
     */
    void logStreamCompletionReport(String model,
                                   int total,
                                   int parsed,
                                   int skipped,
                                   int errors,
                                   int contentChunkCount,
                                   int reasoningChunkCount,
                                   int emitted,
                                   String conclusion) {
        if (!log.isDebugEnabled()) {
            return;
        }
        log.debug("");
        log.debug("╔══════════════════════════════════════════════════════════════╗");
        log.debug("║          【流式处理完成-最终统计报告 V3】                   ║");
        log.debug("╠══════════════════════════════════════════════════════════════╣");
        log.debug("║  模型: {}", model);
        log.debug("║  总接收行数:              {}", total);
        log.debug("║  成功解析JSON的行数:     {}", parsed);
        log.debug("║  跳过的行数:             {}", skipped);
        log.debug("║  JSON解析失败次数:       {}", errors);
        log.debug("║  delta.content 非空chunk: {}", contentChunkCount);
        log.debug("║  reasoning_content 非空:  {}", reasoningChunkCount);
        log.debug("║  实际发给下游次数:       {}", emitted);
        log.debug("║  结论: {}", conclusion);
        log.debug("╚══════════════════════════════════════════════════════════════╝");
        log.debug("");
    }

    /**
     * 真实 AI 多轮问答失败时，复用本地 Mock 生成一个自然的单问题追问，保证面试对话可继续。
     */
    private String buildReplyFallback(String tag, String sessionId, String userMessage,
                                      List<ChatMessageItem> history,
                                      InterviewJobTargetContext jobTargetContext, String feedbackMode,
                                      String interviewMode, Throwable cause) {
        log.warn("[{}] 真实 AI 面试回复失败，改用本地 Mock 兜底, sessionId: {}, cause={}",
                tag, sessionId, cause.getMessage(), cause);
        int messageCount = history == null ? 0 : history.size();
        String fallbackReply = mockInterviewService.generateMockReply(sessionId, userMessage, messageCount, jobTargetContext);
        return applyStructuredImmediateFeedbackToMockReply(applyPersonaToMockReply(fallbackReply, interviewMode), feedbackMode);
    }

    /**
     * 流式问答在请求发出前就发现配置缺失时，直接返回本地 Mock 字符流，避免 SSE 进入错误事件。
     */
    private Publisher<String> buildReplyFallbackStream(String tag, String sessionId, String userMessage,
                                                       List<ChatMessageItem> history,
                                                       InterviewJobTargetContext jobTargetContext, String feedbackMode,
                                                       String interviewMode, Throwable cause) {
        String fallbackReply = buildReplyFallback(tag, sessionId, userMessage, history, jobTargetContext, feedbackMode, interviewMode, cause);
        return Flux.<String>create(sink -> emitFallbackReplyToSink(sink, fallbackReply))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 真实 AI 失败后的本地兜底也要保留人设语气，避免流式故障时体验突然退回普通面试。
     */
    private String applyPersonaToMockReply(String reply, String interviewMode) {
        if (InterviewConstants.MODE_BIG_COMPANY_HR.equalsIgnoreCase(interviewMode)) {
            return "从 HR 视角看，我想继续了解你的行为经历和团队协作方式。"
                    + (reply == null ? "" : "\n\n" + reply);
        }
        if (InterviewConstants.MODE_TECH_LEADER.equalsIgnoreCase(interviewMode)) {
            return "从技术 Leader 视角看，我会继续追问你的技术取舍和个人贡献。"
                    + (reply == null ? "" : "\n\n" + reply);
        }
        if (InterviewConstants.MODE_FOREIGN_INTERVIEWER.equalsIgnoreCase(interviewMode)) {
            return "Let's continue in English. I would like to understand your reasoning and impact more clearly."
                    + (reply == null ? "" : "\n\n" + reply);
        }
        return reply;
    }

    private String applyStructuredImmediateFeedbackToMockReply(String reply, String feedbackMode) {
        if (!InterviewConstants.FEEDBACK_MODE_IMMEDIATE.equalsIgnoreCase(feedbackMode)) {
            return reply;
        }
        String safeReply = reply == null ? "" : reply.trim();
        if (safeReply.contains("<FEEDBACK>")) {
            return safeReply;
        }
        return safeReply + "\n\n<FEEDBACK>\n本题反馈：你的回答有基本方向，但还需要补充更具体的背景、个人动作和结果，避免只用一句话带过。\n</FEEDBACK>";
    }

    private void emitFallbackReplyToSink(FluxSink<String> sink, String fallbackReply) {
        if (fallbackReply == null || fallbackReply.isBlank()) {
            sink.complete();
            return;
        }
        for (int i = 0; i < fallbackReply.length(); i++) {
            if (sink.isCancelled()) {
                return;
            }
            sink.next(fallbackReply.substring(i, i + 1));
        }
        sink.complete();
    }

    /**
     * 判断是否应降级到本地 Mock。
     * 仅网络异常、超时、连接拒绝等基础设施问题才降级；业务异常（如参数错误）应直接抛出。
     */
    private boolean shouldFallbackToLocalMock(Throwable throwable) {
        if (throwable == null) {
            return false;
        }
        String name = throwable.getClass().getName();
        // 网络/连接/超时类异常允许降级
        return name.contains("ConnectException")
                || name.contains("SocketTimeoutException")
                || name.contains("ReadTimeoutException")
                || name.contains("HttpHostConnectException")
                || name.contains("WebClientRequestException")
                || name.contains("IOException")
                || name.contains("WebClientException")
                || (name.contains("IllegalStateException")
                    && throwable.getMessage() != null
                    && throwable.getMessage().contains("密钥")); // 仅 API Key 缺失时降级
    }

    /**
     * 兜底岗位名称只用于本地 Mock 开场问题，避免真实岗位缺失时退化成空字符串。
     */
    private String resolveFallbackJobRole(String jobRole) {
        if (jobRole == null || jobRole.isBlank()) {
            return "软件工程师";
        }
        return jobRole;
    }

    private String makeConclusion(int cNonEmpty, int rNonEmpty, int parseErrors, int parsed, int total) {
        if (parseErrors > 0 && cNonEmpty == 0 && rNonEmpty == 0) {
            return "FAIL - 大量解析失败，可能是响应格式不兼容或网络截断";
        }
        if (parsed == 0) {
            return "FAIL - 没有成功解析任何 JSON 行，可能是 API 返回格式异常";
        }
        if (cNonEmpty > 0) {
            return "SUCCESS - 检测到 " + cNonEmpty + " 个 delta.content chunk，应有内容输出到前端";
        }
        if (rNonEmpty > 0 && cNonEmpty == 0) {
            return "WARNING - 所有有效 chunk 只有 reasoning_content，无 delta.content。" +
                   "当前模型可能为 Reasoning 模型，不适合直接输出给用户。" +
                   "建议换用 standard/instruct 模型";
        }
        return "UNKNOWN - 请检查日志";
    }

    @Override
    @Deprecated
    public EvaluationResult generateEvaluation(String sessionId, List<ChatMessageItem> history) {
        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig();
        String tag = runtimeLogTag(runtimeConfig);
        log.info("[{}] 调用旧版评价接口, sessionId: {}, historySize: {}",
                tag, sessionId, history == null ? 0 : history.size());
        InterviewEvaluationReport report = generateEvaluationReport(sessionId, history, "软件工程师", null, 2, "normal", null);
        try {
            String jsonReport = objectMapper.writeValueAsString(report);
            return new EvaluationResult(report.getOverallScore(), jsonReport);
        } catch (Exception e) {
            log.error("[{}] 序列化评价报告失败", tag, e);
            throw new RuntimeException("评价报告序列化失败", e);
        }
    }

    @Override
    public InterviewEvaluationReport generateEvaluationReport(
            String sessionId,
            List<ChatMessageItem> history,
            String jobRole,
            String jobRoleCode,
            Integer difficulty,
            String interviewMode,
            InterviewJobTargetContext jobTargetContext
    ) {
        return generateEvaluationReport(sessionId, history, jobRole, jobRoleCode, difficulty,
                interviewMode, jobTargetContext, null, false);
    }

    @Override
    public InterviewEvaluationReport generateEvaluationReport(
            String sessionId,
            List<ChatMessageItem> history,
            String jobRole,
            String jobRoleCode,
            Integer difficulty,
            String interviewMode,
            InterviewJobTargetContext jobTargetContext,
            Long userId,
            boolean fallbackToPlatform
    ) {
        RuntimeAiConfig runtimeConfig = resolveRuntimeConfig(userId, fallbackToPlatform);
        String tag = runtimeLogTag(runtimeConfig);
        logRuntimeRoute(tag, runtimeConfig, "interview-evaluation-report");
        // 优先读取流式阶段已缓存的摘要，避免重复调用 AI 摘要
        String cachedSummary = contextCompressor.getCachedSummary(sessionId);
        // 面试结束，清除摘要缓存
        contextCompressor.evictCache(sessionId);
        log.info("[{}] ═══════════════════════════════════════════════", tag);
        log.info("[{}] ║  开始生成 AI 面试评价报告  ║", tag);
        log.info("[{}] ═══════════════════════════════════════════════", tag);
        log.info("[{}] sessionId: {}, jobRole: {}, jobRoleCode: {}, difficulty: {}, mode: {}, historySize: {}",
                tag, sessionId, jobRole, jobRoleCode, difficulty, interviewMode,
                history == null ? 0 : history.size());

        // 使用 AI 压缩生成评价专用摘要（保留最近 N 条完整对话 + 早期对话的全局摘要），确保评价涵盖全流程
        List<ChatMessageItem> reportHistory = contextCompressor.compressForEvaluation(
                history, cachedSummary, userId, fallbackToPlatform);

        String systemPrompt = buildEvaluationSystemPrompt(jobRole, jobRoleCode, difficulty, interviewMode, jobTargetContext);
        String userPrompt = buildEvaluationUserPrompt(reportHistory, jobTargetContext);

        int systemTokens = TokenEstimator.estimateTokens(systemPrompt);
        int userTokens = TokenEstimator.estimateTokens(userPrompt);
        int totalTokens = systemTokens + userTokens;
        log.info("[{}] 评价报告预估token: {}(system:{}, user:{})", tag, totalTokens, systemTokens, userTokens);

        // 安全兜底：压缩后仍超限时，先改用更短结构化摘要，最后才做明确标记的保底截断。
        if (tokenLimitConfig.isTokenLimitEnabled() && totalTokens > tokenLimitConfig.getInterviewEvaluationMax()) {
            log.warn("[{}] 评价报告token预估({})超过限制({})，尝试使用短结构化摘要重建 prompt",
                    tag, totalTokens, tokenLimitConfig.getInterviewEvaluationMax());
            reportHistory = buildCompactEvaluationHistory(history, tokenLimitConfig.getEvaluationRecentMessagesToKeep());
            userPrompt = buildEvaluationUserPrompt(reportHistory, jobTargetContext);
            userTokens = TokenEstimator.estimateTokens(userPrompt);
            totalTokens = systemTokens + userTokens;
            log.info("[{}] 短结构化摘要后预估token: {}(system:{}, user:{})", tag, totalTokens, systemTokens, userTokens);

            if (totalTokens > tokenLimitConfig.getInterviewEvaluationMax()) {
                int reducedKeepRecent = Math.max(2, Math.min(4, tokenLimitConfig.getEvaluationRecentMessagesToKeep()));
                log.warn("[{}] 短结构化摘要仍超限({}>{})，减少最近消息保留数到{}后重建 prompt",
                        tag, totalTokens, tokenLimitConfig.getInterviewEvaluationMax(), reducedKeepRecent);
                reportHistory = buildCompactEvaluationHistory(history, reducedKeepRecent);
                userPrompt = buildEvaluationUserPrompt(reportHistory, jobTargetContext);
                userTokens = TokenEstimator.estimateTokens(userPrompt);
                totalTokens = systemTokens + userTokens;
                log.info("[{}] 减少最近消息后预估token: {}(system:{}, user:{})",
                        tag, totalTokens, systemTokens, userTokens);
            }

            if (totalTokens > tokenLimitConfig.getInterviewEvaluationMax()) {
                userPrompt = truncateEvaluationPromptAsLastResort(
                        tag, userPrompt, systemTokens, tokenLimitConfig.getInterviewEvaluationMax());
                userTokens = TokenEstimator.estimateTokens(userPrompt);
                totalTokens = systemTokens + userTokens;
                log.warn("[{}] 最终保底截断后预估token: {}(system:{}, user:{}), last_resort_truncate=true",
                        tag, totalTokens, systemTokens, userTokens);
            }
        }

        String aiResponse = chat(systemPrompt, userPrompt, runtimeConfig);
        log.info("[{}] AI 评价原始响应长度: {}", tag, aiResponse == null ? 0 : aiResponse.length());

        InterviewEvaluationReport report;
        try {
            report = parseEvaluationResponse(aiResponse, tag);
        } catch (IllegalStateException invalidReport) {
            log.warn("[{}] 面试报告格式不完整，使用同一模型重新生成精简报告, sessionId: {}", tag, sessionId);
            String retryPrompt = systemPrompt + PromptTemplates.load("interview/evaluation-retry");
            report = parseEvaluationResponse(chat(retryPrompt, userPrompt, runtimeConfig), tag);
        }
        calculateOverallScore(report, difficulty);
        mapLegacyFields(report);

        log.info("[{}] 评价报告生成完成, overallScore: {}, hireRecommendation: {}",
                tag, report.getOverallScore(), report.getHireRecommendation());

        return report;
    }

    private String buildEvaluationSystemPrompt(String jobRole, String jobRoleCode, Integer difficulty,
                                               String interviewMode, InterviewJobTargetContext jobTargetContext) {
        log.debug("评价 Prompt 使用默认模板, jobRole: {}, difficulty: {}", jobRole, difficulty);
        return buildDefaultEvaluationSystemPrompt(jobRole, difficulty, interviewMode)
                + buildJobTargetEvaluationPrompt(jobTargetContext);
    }

    private String buildDefaultEvaluationSystemPrompt(String jobRole, Integer difficulty, String interviewMode) {
        String difficultyDesc = InterviewConstants.getDifficultyDescription(difficulty);
        String modeDesc = getEvaluationModeDescription(interviewMode);

        String prompt = PromptTemplates.load("interview/evaluation-system");
        return prompt.replace("PLACEHOLDER1", jobRole)
                     .replace("PLACEHOLDER2", difficultyDesc)
                     .replace("PLACEHOLDER3", modeDesc);
    }

    /**
     * 评价报告里保留本次面试官人设，确保反馈口径和练习过程一致。
     */
    private String getEvaluationModeDescription(String interviewMode) {
        if (InterviewConstants.MODE_STRESS.equalsIgnoreCase(interviewMode)) {
            return "压力面试";
        }
        if (InterviewConstants.MODE_BIG_COMPANY_HR.equalsIgnoreCase(interviewMode)) {
            return "大厂 HR 面";
        }
        if (InterviewConstants.MODE_TECH_LEADER.equalsIgnoreCase(interviewMode)) {
            return "技术 Leader 面";
        }
        if (InterviewConstants.MODE_FOREIGN_INTERVIEWER.equalsIgnoreCase(interviewMode)) {
            return "外企面试官";
        }
        if (InterviewConstants.MODE_JOB_TARGETED.equalsIgnoreCase(interviewMode)) {
            return "岗位定向模拟";
        }
        return "普通面试";
    }

    private String buildEvaluationUserPrompt(List<ChatMessageItem> history, InterviewJobTargetContext jobTargetContext) {
        String context = "";
        if (jobTargetContext != null && Boolean.TRUE.equals(jobTargetContext.getJobTargeted())) {
            context = PromptTemplates.load("interview/evaluation-context-intro")
                    + buildJobTargetContextSummary(jobTargetContext) + "\n\n";
        }
        StringBuilder sb = new StringBuilder();
        appendEffectiveEvaluationRounds(sb, history);

        List<ChatMessageItem> detailHistory = trimTrailingUnansweredInterviewerMessages(history);
        if (detailHistory != null && !detailHistory.isEmpty()) {
            for (ChatMessageItem item : detailHistory) {
                String role = "user".equalsIgnoreCase(item.role()) ? "候选人" : "面试官";
                sb.append("【").append(role).append("】\n");
                sb.append(item.content()).append("\n\n");
            }
        } else {
            sb.append("（暂无对话记录）\n");
        }

        return PromptTemplates.load("interview/evaluation-user").formatted(context, sb);
    }

    /**
     * 报告 prompt 超限时使用更短的结构化摘要保留全局视角，再追加最近消息作为评分证据。
     */
    private List<ChatMessageItem> buildCompactEvaluationHistory(List<ChatMessageItem> history, int keepRecent) {
        if (history == null || history.isEmpty()) {
            return history;
        }
        List<ChatMessageItem> compactHistory = new ArrayList<>();
        compactHistory.add(new ChatMessageItem("system", buildLocalEvaluationLimitSummary(history)));

        int safeKeepRecent = Math.min(Math.max(keepRecent, 0), history.size());
        if (safeKeepRecent > 0) {
            compactHistory.addAll(history.subList(history.size() - safeKeepRecent, history.size()));
        }
        return compactHistory;
    }

    private String buildLocalEvaluationLimitSummary(List<ChatMessageItem> history) {
        StringBuilder summary = new StringBuilder();
        summary.append("[评估参考摘要 - token 降级]\n");
        summary.append("总消息数：").append(history.size()).append("\n");

        int assistantCount = 0;
        int userCount = 0;
        for (ChatMessageItem item : history) {
            if ("assistant".equalsIgnoreCase(item.role())) {
                assistantCount++;
            } else if ("user".equalsIgnoreCase(item.role())) {
                userCount++;
            }
        }
        summary.append("面试官消息数：").append(assistantCount).append("；候选人回答数：").append(userCount).append("\n");
        summary.append("核心问答摘录：\n");

        int roundNo = 0;
        int writtenRounds = 0;
        String pendingQuestion = null;
        for (ChatMessageItem item : history) {
            if ("assistant".equalsIgnoreCase(item.role())) {
                pendingQuestion = trimPromptText(item.content(), 90);
            } else if ("user".equalsIgnoreCase(item.role()) && pendingQuestion != null) {
                roundNo++;
                if (writtenRounds < 8) {
                    summary.append("- 第").append(roundNo).append("轮：问=")
                            .append(pendingQuestion)
                            .append("；答=")
                            .append(trimPromptText(item.content(), 120))
                            .append("\n");
                    writtenRounds++;
                }
                pendingQuestion = null;
            }
        }
        if (roundNo > writtenRounds) {
            summary.append("- 其余").append(roundNo - writtenRounds)
                    .append("轮已压缩，仅保留在最近消息中作为直接评分证据。\n");
        }
        if (pendingQuestion != null) {
            summary.append("- 尾部存在未回答追问：").append(pendingQuestion)
                    .append("，只作为上一轮追问上下文，不作为独立 0 分题。\n");
        }
        return trimPromptText(summary.toString(), 1200);
    }

    private String truncateEvaluationPromptAsLastResort(
            String tag,
            String userPrompt,
            int systemTokens,
            int maxTokens) {
        int maxUserTokens = Math.max(500, maxTokens - systemTokens);
        int maxChars = Math.max(1000, maxUserTokens * 2);
        if (userPrompt == null || userPrompt.length() <= maxChars) {
            return userPrompt;
        }
        log.warn("[{}] 评价报告 prompt 经过摘要压缩后仍超限，执行最终保底截断, maxChars={}, last_resort_truncate=true",
                tag, maxChars);
        return userPrompt.substring(0, maxChars)
                + PromptTemplates.load("interview/evaluation-truncated");
    }

    /**
     * 报告详情里的原始对话只保留到最后一个候选人回答，避免把未回答的尾部追问当成 0 分题。
     */
    private List<ChatMessageItem> trimTrailingUnansweredInterviewerMessages(List<ChatMessageItem> history) {
        if (history == null || history.isEmpty()) {
            return history;
        }

        int lastUserIndex = -1;
        for (int i = history.size() - 1; i >= 0; i--) {
            ChatMessageItem item = history.get(i);
            if (item != null && "user".equalsIgnoreCase(item.role())) {
                lastUserIndex = i;
                break;
            }
        }
        if (lastUserIndex < 0) {
            return List.of();
        }
        return new ArrayList<>(history.subList(0, lastUserIndex + 1));
    }

    /**
     * 将原始聊天记录压缩成“问题-回答-后续反馈/追问”轮次，防止报告生成时只看到松散消息而漏评候选人的有效回答。
     */
    private void appendEffectiveEvaluationRounds(StringBuilder sb, List<ChatMessageItem> history) {
        List<EvaluationRound> rounds = buildEffectiveEvaluationRounds(history);
        if (rounds.isEmpty()) {
            return;
        }

        sb.append("有效问答轮次总数：").append(rounds.size()).append("\n");
        sb.append("questionPerformance/roundReviews 必须优先覆盖以上有效问答轮次；若有效轮次不超过15轮，不得少于有效轮次总数；若超过15轮，保留最关键的15轮并在summary说明筛选依据。\n\n");
        sb.append("尾部未回答规则：后续反馈或追问只作为上一轮回答的上下文；如果某条面试官消息后面没有候选人回答，不得把它作为独立 questionPerformance/roundReviews 条目，也不得因该未回答追问给 0 分。\n\n");
        for (EvaluationRound round : rounds) {
            sb.append("【有效问答轮次").append(round.roundNo()).append("】\n");
            sb.append("问题：").append(round.question()).append("\n");
            sb.append("回答：").append(round.answer()).append("\n");
            if (round.followUp() != null && !round.followUp().isBlank()) {
                sb.append("后续反馈或追问：").append(round.followUp()).append("\n");
            }
            sb.append("\n");
        }
    }

    /**
     * 以候选人回答作为有效轮次锚点：最近一条面试官消息是问题，下一条面试官消息是反馈或追问。
     */
    private List<EvaluationRound> buildEffectiveEvaluationRounds(List<ChatMessageItem> history) {
        List<EvaluationRound> rounds = new ArrayList<>();
        if (history == null || history.isEmpty()) {
            return rounds;
        }

        String lastInterviewerMessage = null;
        for (int i = 0; i < history.size(); i++) {
            ChatMessageItem item = history.get(i);
            if (item == null || item.content() == null || item.content().isBlank()) {
                continue;
            }
            if (!"user".equalsIgnoreCase(item.role())) {
                lastInterviewerMessage = item.content().trim();
                continue;
            }
            if (lastInterviewerMessage == null || lastInterviewerMessage.isBlank()) {
                continue;
            }

            String followUp = null;
            for (int j = i + 1; j < history.size(); j++) {
                ChatMessageItem next = history.get(j);
                if (next == null || next.content() == null || next.content().isBlank()) {
                    continue;
                }
                if (!"user".equalsIgnoreCase(next.role())) {
                    followUp = next.content().trim();
                    break;
                }
            }
            rounds.add(new EvaluationRound(rounds.size() + 1, lastInterviewerMessage, item.content().trim(), followUp));
        }
        return rounds;
    }

    private record EvaluationRound(int roundNo, String question, String answer, String followUp) {
    }

    private InterviewEvaluationReport parseEvaluationResponse(String aiResponse, String tag) {
        if (aiResponse == null || aiResponse.isBlank()) {
            throw new IllegalStateException("AI 评价报告内容为空");
        }

        // 从对象起点交给 Jackson 读取一个完整根对象，保留字符串中的括号并允许外围代码围栏。
        int start = aiResponse.indexOf('{');
        if (start < 0) throw new IllegalStateException("AI 评价报告缺少 JSON 对象");
        try (var parser = objectMapper.getFactory().createParser(aiResponse.substring(start))) {
            JsonNode root = objectMapper.readTree(parser);
            for (String dimension : InterviewConstants.getDimensionWeights(2).keySet()) {
                JsonNode score = root.path(dimension).path("score");
                if (!score.isIntegralNumber() || !score.canConvertToInt() || score.intValue() < 0 || score.intValue() > 100) {
                    throw new IllegalStateException("AI 评价报告维度缺少有效分数：" + dimension);
                }
            }
            InterviewEvaluationReport report = objectMapper.treeToValue(root, InterviewEvaluationReport.class);
            normalizeReportCollections(report);
            normalizeDimensionScores(report);
            log.info("[{}] 评价报告 JSON 解析成功", tag);
            return report;
        } catch (java.io.IOException invalidJson) {
            throw new IllegalStateException("AI 评价报告 JSON 解析失败");
        }
    }

    private void normalizeDimensionScores(InterviewEvaluationReport report) {
        normalizeDimensionScore(report.getTechnicalDepth());
        normalizeDimensionScore(report.getProjectExpression());
        normalizeDimensionScore(report.getCommunication());
        normalizeDimensionScore(report.getProblemSolving());
        normalizeDimensionScore(report.getPressureResistance());
        normalizeDimensionScore(report.getJobMatch());
    }

    /**
     * 统一把 AI 报告中的 null 数组字段归一化为空列表，避免有效报告在兼容映射时被 NPE 打回默认报告。
     */
    private void normalizeReportCollections(InterviewEvaluationReport report) {
        if (report == null) return;
        if (report.getStrengths() == null) report.setStrengths(new ArrayList<>());
        if (report.getWeaknesses() == null) report.setWeaknesses(new ArrayList<>());
        if (report.getCriticalIssues() == null) report.setCriticalIssues(new ArrayList<>());
        if (report.getQuestionPerformance() == null) report.setQuestionPerformance(new ArrayList<>());
        if (report.getRoundReviews() == null) report.setRoundReviews(new ArrayList<>());
        if (report.getFollowUpLossPoints() == null) report.setFollowUpLossPoints(new ArrayList<>());
        if (report.getCommonLossPatterns() == null) report.setCommonLossPatterns(new ArrayList<>());
        if (report.getImmediateActions() == null) report.setImmediateActions(new ArrayList<>());
        if (report.getImprovementSuggestions() == null) report.setImprovementSuggestions(new ArrayList<>());
        if (report.getRedFlags() == null) report.setRedFlags(new ArrayList<>());
        if (report.getMissingCompetencies() == null) report.setMissingCompetencies(new ArrayList<>());
        if (report.getInterviewPerformanceTags() == null) report.setInterviewPerformanceTags(new ArrayList<>());
        if (report.getRejectionReasons() == null) report.setRejectionReasons(new ArrayList<>());
        if (report.getSuggestions() == null) report.setSuggestions(new ArrayList<>());
        if (report.getImprovements() == null) report.setImprovements(new ArrayList<>());
    }

    private void normalizeDimensionScore(InterviewEvaluationReport.DimensionScore ds) {
        if (ds == null) return;
        if (ds.getStrengths() == null) ds.setStrengths(new ArrayList<>());
        if (ds.getWeaknesses() == null) ds.setWeaknesses(new ArrayList<>());
    }

    private void calculateOverallScore(InterviewEvaluationReport report, Integer difficulty) {
        Map<String, Double> weights = InterviewConstants.getDimensionWeights(difficulty);
        double weightedScore = 0;

        if (report.getTechnicalDepth() != null && report.getTechnicalDepth().getScore() != null)
            weightedScore += report.getTechnicalDepth().getScore() * weights.get("technicalDepth");
        if (report.getProjectExpression() != null && report.getProjectExpression().getScore() != null)
            weightedScore += report.getProjectExpression().getScore() * weights.get("projectExpression");
        if (report.getCommunication() != null && report.getCommunication().getScore() != null)
            weightedScore += report.getCommunication().getScore() * weights.get("communication");
        if (report.getProblemSolving() != null && report.getProblemSolving().getScore() != null)
            weightedScore += report.getProblemSolving().getScore() * weights.get("problemSolving");
        if (report.getPressureResistance() != null && report.getPressureResistance().getScore() != null)
            weightedScore += report.getPressureResistance().getScore() * weights.get("pressureResistance");
        if (report.getJobMatch() != null && report.getJobMatch().getScore() != null)
            weightedScore += report.getJobMatch().getScore() * weights.get("jobMatch");

        int finalScore = (int) Math.round(weightedScore);
        report.setOverallScore(finalScore);
        report.setPassProbability(finalScore);

        if (finalScore >= 90) report.setLevel("S");
        else if (finalScore >= 80) report.setLevel("A");
        else if (finalScore >= 70) report.setLevel("B");
        else if (finalScore >= 60) report.setLevel("C");
        else report.setLevel("D");
    }

    private void mapLegacyFields(InterviewEvaluationReport report) {
        normalizeReportCollections(report);
        com.fasterxml.jackson.databind.node.ObjectNode dimensions = objectMapper.createObjectNode();
        if (report.getTechnicalDepth() != null) {
            dimensions.put("technicalDepth", report.getTechnicalDepth().getScore());
        }
        if (report.getProjectExpression() != null) {
            dimensions.put("projectExpression", report.getProjectExpression().getScore());
        }
        if (report.getCommunication() != null) {
            dimensions.put("communication", report.getCommunication().getScore());
        }
        if (report.getProblemSolving() != null) {
            dimensions.put("problemSolving", report.getProblemSolving().getScore());
        }
        dimensions.put("systemDesign", report.getTechnicalDepth() != null ? report.getTechnicalDepth().getScore() : 60);
        report.setDimensions(dimensions);

        report.setSuggestions(new ArrayList<>(report.getImprovementSuggestions()));
        report.setImprovements(new ArrayList<>(report.getWeaknesses()));
    }

    private String chat(String systemPrompt, String userPrompt, RuntimeAiConfig runtimeConfig) {
        String tag = runtimeLogTag(runtimeConfig);
        String apiKey = runtimeConfig.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未找到可用的面试 AI 密钥，请检查管理端激活配置或环境变量");
        }

        RequestBody request = new RequestBody();
        request.model = runtimeConfig.model();
        request.messages = List.of(
                new Message("system", systemPrompt),
                new Message("user", userPrompt)
        );
        // 评价报告字段多且文本长，输出上限低会导致模型返回半截 JSON。
        request.max_tokens = 8192;
        request.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);

        try {
            log.info("[{}] ═══════════════════════════════════════════════", tag);
            log.info("[{}] ║  非流式请求参数验证  ║", tag);
            log.info("[{}] ═══════════════════════════════════════════════", tag);
            log.info("[{}] 请求地址: {}{}, source: {}, configType: {}",
                    tag, runtimeConfig.baseUrl(), runtimeConfig.endpoint(), runtimeConfig.source(), runtimeConfig.configType());
            log.info("[{}] model: {}", tag, runtimeConfig.model());
            if (request.thinking != null) {
                log.info("[{}] thinking.type: {}", tag, request.thinking.type);
            } else {
                log.info("[{}] thinking: 未设置", tag);
            }
            log.info("[{}] ═══════════════════════════════════════════════", tag);
            RestClient.Builder builder = restClientBuilder
                    .baseUrl(runtimeConfig.baseUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            // 【超时保障】默认 3 分钟，DB 配置值范围 [120s, 300s]，确保大型思考模型有足够响应时间。
            int readTimeout = 180_000;
            if (runtimeConfig.timeoutMs() != null && runtimeConfig.timeoutMs() > 0) {
                readTimeout = Math.max(Math.min(runtimeConfig.timeoutMs(), 300_000), 120_000);
            }
            SimpleClientHttpRequestFactory customFactory = new SimpleClientHttpRequestFactory();
            customFactory.setConnectTimeout(10000);
            customFactory.setReadTimeout(readTimeout);
            builder = builder.requestFactory(customFactory);
            log.info("[{}] HTTP 超时: {}ms", tag, readTimeout);
            RestClient runtimeRestClient = builder.build();

            String responseText = aiCircuitBreaker.execute(
                    INTERVIEW_AI_BREAKER,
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

            String result = response.choices.get(0).message.content;
            log.info("[{}] AI 调用成功, responseLength: {}", tag, result == null ? 0 : result.length());
            return sanitizePromptLeakOutput(result);

        } catch (Exception e) {
            log.error("[{}] AI 调用失败", tag, e);
            if (UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equals(runtimeConfig.source())) {
                throwCustomAiFailure(runtimeConfig, e);
            }
            throw new RuntimeException("AI 面试回复生成失败: " + e.getMessage(), e);
        }
    }

    private String chatWithMessages(List<Message> messages, RuntimeAiConfig runtimeConfig) {
        String tag = runtimeLogTag(runtimeConfig);
        String apiKey = runtimeConfig.apiKey();
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException("未找到可用的面试 AI 密钥，请检查管理端激活配置或环境变量");
        }

        RequestBody request = new RequestBody();
        request.model = runtimeConfig.model();
        request.messages = messages;
        request.thinking = buildThinkingConfig(runtimeConfig.model(), runtimeConfig.thinkingMode(), tag);
        log.debug("[{}] 消息摘要: {}", tag, buildMessageSummary(messages));

        try {
            log.info("[{}] ═══════════════════════════════════════════════", tag);
            log.info("[{}] ║  多轮对话请求参数验证  ║", tag);
            log.info("[{}] ═══════════════════════════════════════════════", tag);
            log.info("[{}] 请求地址: {}{}, source: {}, configType: {}",
                    tag, runtimeConfig.baseUrl(), runtimeConfig.endpoint(), runtimeConfig.source(), runtimeConfig.configType());
            log.info("[{}] model: {}", tag, runtimeConfig.model());
            if (request.thinking != null) {
                log.info("[{}] thinking.type: {}", tag, request.thinking.type);
            } else {
                log.info("[{}] thinking: 未设置", tag);
            }
            log.info("[{}] ═══════════════════════════════════════════════", tag);
            RestClient.Builder builder = restClientBuilder
                    .baseUrl(runtimeConfig.baseUrl())
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE);
            // 【超时保障】默认 3 分钟，DB 配置值范围 [120s, 300s]，确保大型思考模型有足够响应时间。
            int readTimeout = 180_000;
            if (runtimeConfig.timeoutMs() != null && runtimeConfig.timeoutMs() > 0) {
                readTimeout = Math.max(Math.min(runtimeConfig.timeoutMs(), 300_000), 120_000);
            }
            SimpleClientHttpRequestFactory customFactory = new SimpleClientHttpRequestFactory();
            customFactory.setConnectTimeout(10000);
            customFactory.setReadTimeout(readTimeout);
            builder = builder.requestFactory(customFactory);
            log.info("[{}] HTTP 超时: {}ms", tag, readTimeout);
            RestClient runtimeRestClient = builder.build();

            String responseText = aiCircuitBreaker.execute(
                    INTERVIEW_AI_BREAKER,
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

            String result = response.choices.get(0).message.content;
            log.info("[{}] AI 调用成功, responseLength: {}", tag, result == null ? 0 : result.length());
            return sanitizePromptLeakOutput(result);

        } catch (Exception e) {
            log.error("[{}] AI 调用失败", tag, e);
            if (UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equals(runtimeConfig.source())) {
                throwCustomAiFailure(runtimeConfig, e);
            }
            throw new RuntimeException("AI 面试回复生成失败: " + e.getMessage(), e);
        }
    }

    private List<Message> buildConversationMessages(List<ChatMessageItem> history, String currentUserMessage, String jobRole,
                                                    String jobRoleCode, Integer difficulty, String interviewMode,
                                                    InterviewJobTargetContext jobTargetContext, String feedbackMode,
                                                    Integer interactionType, String tag, int round) {
        java.util.List<Message> messages = new java.util.ArrayList<>();

        String systemPrompt = buildSystemPromptFromJobRole(history, jobRole, jobRoleCode, difficulty, interviewMode, jobTargetContext, feedbackMode, interactionType);
        String endingRules = PromptTemplates.load("interview/turn-ending").formatted(round,
                InterviewTurnPolicy.MIN_ROUNDS, InterviewTurnPolicy.NON_ANSWER_LIMIT, InterviewTurnPolicy.END_SIGNAL);
        messages.add(new Message("system", systemPrompt + endingRules));

        int historyUserCount = 0;
        int historyAssistantCount = 0;

        if (history != null && !history.isEmpty()) {
            for (ChatMessageItem item : history) {
                String role = item.role();
                String content = item.content();
                if (content == null || content.isBlank()) {
                    continue;
                }
                String mappedRole = "user".equalsIgnoreCase(role) ? "user" : "assistant";
                messages.add(new Message(mappedRole, content));
                if ("user".equalsIgnoreCase(mappedRole)) {
                    historyUserCount++;
                } else {
                    historyAssistantCount++;
                }
            }
        }

        // 防止前端重试导致重复 user 消息：history 中已包含上次持久化的 user 消息，
        // 而 currentUserMessage 仍被显式传入，需去重
        boolean userMessageAppended = false;
        if (currentUserMessage != null && !currentUserMessage.isBlank()) {
            boolean alreadyInHistory = !messages.isEmpty()
                    && "user".equals(messages.get(messages.size() - 1).role)
                    && currentUserMessage.trim().equals(messages.get(messages.size() - 1).content.trim());
            if (!alreadyInHistory) {
                messages.add(new Message("user", currentUserMessage));
                userMessageAppended = true;
            }
        }

        int totalMessages = messages.size();
        int totalUserCount = historyUserCount + (userMessageAppended ? 1 : 0);
        String firstRole = totalMessages > 0 ? messages.get(0).role : "none";
        String lastRole = totalMessages > 0 ? messages.get(totalMessages - 1).role : "none";
        log.info("[{}] ═══════════════════════════════════════════════", tag);
        log.info("[{}] ║  对话消息组装完成  ║", tag);
        log.info("[{}] ═══════════════════════════════════════════════", tag);
        log.info("[{}] 总消息数: {} (system:1, user:{}, assistant:{}), feedbackMode: {}, feedbackInstructionIncluded: {}",
                tag, totalMessages, totalUserCount, historyAssistantCount,
                feedbackMode, InterviewConstants.FEEDBACK_MODE_IMMEDIATE.equalsIgnoreCase(feedbackMode));
        log.info("[{}] 首条消息角色: {}, 末条消息角色: {}", tag, firstRole, lastRole);
        log.info("[{}] 是否包含历史: {} (历史user数:{}, 历史assistant数:{})",
                tag, historyUserCount + historyAssistantCount > 0, historyUserCount, historyAssistantCount);
        log.info("[{}] ═══════════════════════════════════════════════", tag);

        return messages;
    }

    /**
     * 优先从当前会话读取真实岗位名称。
     * 说明：多轮对话阶段如果只依赖历史消息推断岗位，容易退化成"软件工程师"这种泛化岗位。
     */
    private String resolveCurrentJobRole(String sessionId, List<ChatMessageItem> history,
                                          String jobRoleCode, String providedJobRole) {
        // 优先使用调用方传入的 jobRole（从预加载 session 获取）
        if (providedJobRole != null && !providedJobRole.isBlank()) {
            return providedJobRole;
        }
        String mappedJobRole = mapJobRoleCodeToName(jobRoleCode);
        if (!mappedJobRole.isBlank()) {
            return mappedJobRole;
        }
        // 兜底：从 DB 查询（兼容其他调用方未传 jobRole 的场景）
        if (sessionId != null && !sessionId.isBlank()) {
            try {
                InterviewSession session = interviewSessionMapper.selectOne(
                        new LambdaQueryWrapper<InterviewSession>()
                                .eq(InterviewSession::getSessionId, sessionId)
                                .last("limit 1")
                );
                if (session != null && session.getJobRole() != null && !session.getJobRole().isBlank()) {
                    return session.getJobRole();
                }
            } catch (Exception e) {
                log.warn("根据 sessionId 读取岗位名称失败, sessionId: {}", sessionId, e);
            }
        }
        if (history != null && !history.isEmpty()) {
            String first = history.get(0).content();
            if (first != null && first.contains("前端")) {
                return "前端开发工程师";
            }
        }
        return "软件工程师";
    }

    /**
     * 根据岗位编码做最小范围的名称映射。
     * 用途：当数据库 Prompt 缺失时，至少保证系统 Prompt 仍然贴近用户选择的真实岗位。
     */
    /**
     * 解析面试模式。
     * 优先使用 Service 层传入的已持久化模式；缺失时再按 sessionId 兜底读取，兼容旧调用链。
     */
    private String resolveInterviewMode(String sessionId, String providedInterviewMode) {
        String providedMode = normalizeInterviewMode(providedInterviewMode);
        if (providedMode != null) {
            return providedMode;
        }
        if (sessionId == null || sessionId.isBlank()) return InterviewConstants.MODE_NORMAL;
        try {
            InterviewSession session = interviewSessionMapper.selectOne(
                    new LambdaQueryWrapper<InterviewSession>()
                            .eq(InterviewSession::getSessionId, sessionId)
                            .last("limit 1"));
            String storedMode = normalizeInterviewMode(session == null ? null : session.getInterviewMode());
            if (storedMode != null) {
                return storedMode;
            }
        } catch (Exception e) {
            log.warn("读取 interviewMode 失败, sessionId: {}", sessionId, e);
        }
        return InterviewConstants.MODE_NORMAL;
    }

    private String normalizeInterviewMode(String interviewMode) {
        if (interviewMode == null || interviewMode.isBlank()) {
            return null;
        }
        String normalizedMode = interviewMode.toLowerCase(Locale.ROOT).trim();
        return InterviewConstants.isSupportedInterviewMode(normalizedMode)
                ? normalizedMode
                : InterviewConstants.MODE_NORMAL;
    }

    private String mapJobRoleCodeToName(String jobRoleCode) {
        if (jobRoleCode == null || jobRoleCode.isBlank()) {
            return "";
        }
        String normalized = jobRoleCode.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "frontend", "frontend_engineer", "web_frontend" -> "前端开发工程师";
            case "backend", "backend_engineer", "java_engineer" -> "后端开发工程师";
            case "test_engineer", "qa_engineer", "software_test" -> "软件测试工程师";
            case "product_manager" -> "产品经理";
            case "algorithm_engineer" -> "算法工程师";
            default -> "";
        };
    }

    private String buildSystemPromptFromJobRole(List<ChatMessageItem> history, String jobRole, String jobRoleCode, Integer difficulty,
                                                String interviewMode, InterviewJobTargetContext jobTargetContext,
                                                String feedbackMode, Integer interactionType) {
        String resolvedJobRole = jobRole;
        if (resolvedJobRole == null || resolvedJobRole.isBlank()) {
            resolvedJobRole = mapJobRoleCodeToName(jobRoleCode);
        }
        if ((resolvedJobRole == null || resolvedJobRole.isBlank()) && history != null && !history.isEmpty()) {
            String first = history.get(0).content();
            if (first != null) {
                int idx = first.indexOf("岗位");
                if (idx >= 0) {
                    int start = idx;
                    int end = Math.min(start + 50, first.length());
                    resolvedJobRole = first.substring(Math.max(0, start - 10), end);
                }
            }
        }
        if (resolvedJobRole == null || resolvedJobRole.isBlank()) {
            resolvedJobRole = "软件工程师";
        }
        return buildSystemPrompt(resolvedJobRole, jobRoleCode, difficulty, interviewMode, jobTargetContext, feedbackMode, interactionType);
    }

    private String buildSystemPrompt(String jobRole, String jobRoleCode, Integer difficulty,
                                     String interviewMode, InterviewJobTargetContext jobTargetContext, String feedbackMode,
                                     Integer interactionType) {
        String voiceInstruction = buildVoiceInteractionInstruction(interactionType);
        if (InterviewConstants.FEEDBACK_MODE_IMMEDIATE.equalsIgnoreCase(feedbackMode)) {
            log.info("使用每题反馈独立 Prompt, jobRole: {}, difficulty: {}", jobRole, difficulty);
            return buildImmediateFeedbackSystemPrompt(jobRole, difficulty)
                    + buildJobTargetInstruction(jobTargetContext, jobRole)
                    + buildInterviewerPersonaInstruction(interviewMode)
                    + buildPromptLeakGuardInstruction()
                    + voiceInstruction;
        }
        // 压力面试：使用独立的默认模板，不查数据库
        if ("stress".equalsIgnoreCase(interviewMode)) {
            log.info("使用压力面试 Prompt, jobRole: {}, difficulty: {}", jobRole, difficulty);
            return buildStressSystemPrompt(jobRole, difficulty)
                    + buildJobTargetInstruction(jobTargetContext, jobRole)
                    + buildInterviewerPersonaInstruction(interviewMode)
                    + buildPromptLeakGuardInstruction()
                    + voiceInstruction;
        }
        // 普通面试：原有逻辑不变
        SysPrompt dbPrompt = null;
        if (jobRoleCode != null && !jobRoleCode.isBlank()) {
            dbPrompt = sysPromptService.getActivePromptByJobRole(
                    PromptConstants.SCENARIO_INTERVIEW, jobRoleCode, difficulty);
        }
        if (dbPrompt != null && dbPrompt.getPromptContent() != null && !dbPrompt.getPromptContent().isBlank()) {
            log.info("使用数据库配置的 Prompt, jobRoleCode: {}, difficulty: {}, promptId: {}",
                    jobRoleCode, difficulty, dbPrompt.getId());
            return dbPrompt.getPromptContent()
                    + buildJobTargetInstruction(jobTargetContext, jobRole)
                    + buildInterviewerPersonaInstruction(interviewMode)
                    + buildPromptLeakGuardInstruction()
                    + voiceInstruction;
        }
        log.debug("使用默认模板 Prompt, jobRole: {}, difficulty: {}", jobRole, difficulty);
        return buildDefaultSystemPrompt(jobRole, difficulty)
                + buildJobTargetInstruction(jobTargetContext, jobRole)
                + buildInterviewerPersonaInstruction(interviewMode)
                + buildPromptLeakGuardInstruction()
                + voiceInstruction;
    }

    /**
     * 语音面试专用输出约束。
     * 说明：语音模式会逐句朗读 SSE 内容，因此必须避免 Markdown、表格和长段落影响播报体验。
     */
    private String buildVoiceInteractionInstruction(Integer interactionType) {
        if (!Integer.valueOf(InterviewConstants.INTERACTION_TYPE_VOICE).equals(interactionType)) {
            return "";
        }
        return PromptTemplates.load("interview/voice");
    }

    /**
     * 固定面试官人设补充指令。
     * 本轮只支持三个受控人设，不接受用户自定义，避免 Prompt 风格不可控。
     */
    private String buildImmediateFeedbackSystemPrompt(String jobRole, Integer difficulty) {
        String difficultyDesc = InterviewConstants.getDifficultyLabel(difficulty == null ? 2 : difficulty);
        return PromptTemplates.load("interview/immediate-feedback").replace("PLACEHOLDER_JOB", jobRole != null ? jobRole : "软件工程师")
                .replace("PLACEHOLDER_DIFF", difficultyDesc);
    }

    private String buildInterviewerPersonaInstruction(String interviewMode) {
        if (InterviewConstants.MODE_BIG_COMPANY_HR.equalsIgnoreCase(interviewMode)) {
            return PromptTemplates.load("interview/persona-hr");
        }
        if (InterviewConstants.MODE_TECH_LEADER.equalsIgnoreCase(interviewMode)) {
            return PromptTemplates.load("interview/persona-tech-leader");
        }
        if (InterviewConstants.MODE_FOREIGN_INTERVIEWER.equalsIgnoreCase(interviewMode)) {
            return PromptTemplates.load("interview/persona-international");
        }
        return "";
    }

    private String buildDefaultSystemPrompt(String jobRole, Integer difficulty) {
        String difficultyDesc = InterviewConstants.getDifficultyLabel(difficulty == null ? 2 : difficulty);

        String prompt = PromptTemplates.load("interview/standard");
        return prompt.replace("PLACEHOLDER_JOB", jobRole)
                     .replace("PLACEHOLDER_DIFF", difficultyDesc);
    }

    /**
     * 压力面试专用 System Prompt
     * 目标：通过有意图的施压行为，观察候选人被质疑、被推向边界时的真实反应
     */
    private String buildStressSystemPrompt(String jobRole, Integer difficulty) {
        String difficultyDesc = InterviewConstants.getDifficultyDescription(difficulty);

        // 分级施压策略
        String pressureLevel = switch (difficulty == null ? 2 : difficulty) {
            case 1 -> PromptTemplates.load("interview/stress-junior");
            case 3 -> PromptTemplates.load("interview/stress-senior");
            default -> PromptTemplates.load("interview/stress-mid");
        };

        String prompt = PromptTemplates.load("interview/stress");
        return prompt.replace("PLACEHOLDER_JOB", jobRole)
                     .replace("PLACEHOLDER_DIFF", difficultyDesc)
                     .replace("PRESSURE_LEVEL_PLACEHOLDER", pressureLevel);
    }

    private String buildOpeningUserPrompt(String jobRole, Integer difficulty, InterviewJobTargetContext jobTargetContext) {
        String diffText = InterviewConstants.getDifficultyLabel(difficulty == null ? 2 : difficulty);
        boolean hasResume = hasResumeContext(jobTargetContext);

        String prompt = String.format(PromptTemplates.load("interview/opening-user"),
                jobRole != null ? jobRole : "软件工程师",
                diffText,
                hasResume ? PromptTemplates.load("interview/opening-with-resume") : PromptTemplates.load("interview/opening-without-resume")
        );

        return prompt + buildOpeningContextPrompt(jobTargetContext);
    }

    private String buildJobTargetInstruction(InterviewJobTargetContext jobTargetContext, String jobRole) {
        boolean hasResume = hasResumeContext(jobTargetContext);
        boolean hasJd = jobTargetContext != null
                && jobTargetContext.getJdText() != null
                && !jobTargetContext.getJdText().isBlank();
        boolean jobTargeted = jobTargetContext != null && Boolean.TRUE.equals(jobTargetContext.getJobTargeted());

        StringBuilder instruction = new StringBuilder(PromptTemplates.load("interview/rules"));

        if (hasResume) {
            instruction.append(PromptTemplates.load("interview/with-resume"));
        } else {
            instruction.append(PromptTemplates.load("interview/without-resume"));
        }

        if (jobTargeted && hasJd) {
            instruction.append(PromptTemplates.load("interview/targeted-with-jd"));
        } else if (jobTargeted) {
            instruction.append(PromptTemplates.load("interview/targeted-without-jd"));
        } else if (hasResume) {
            instruction.append(PromptTemplates.load("interview/standard-with-resume"));
        } else {
            instruction.append(PromptTemplates.load("interview/standard-without-resume"));
        }

        String contextSummary = buildJobTargetContextSummary(jobTargetContext);
        if (!contextSummary.isBlank()) {
            instruction.append("\n【可用上下文】\n").append(contextSummary);
        }
        instruction.append("\n你正在面试的岗位是：").append(jobRole != null ? jobRole : "软件工程师");
        return instruction.toString();
    }

    private String buildOpeningContextPrompt(InterviewJobTargetContext jobTargetContext) {
        if (jobTargetContext == null) {
            return "";
        }
        String summary = buildJobTargetContextSummary(jobTargetContext);
        if (summary.isBlank()) {
            return "";
        }
        String title = Boolean.TRUE.equals(jobTargetContext.getJobTargeted())
                ? PromptTemplates.load("interview/opening-targeted-intro")
                : PromptTemplates.load("interview/opening-resume-intro");
        return "\n\n" + title + "\n" + summary;
    }

    private String buildJobTargetEvaluationPrompt(InterviewJobTargetContext jobTargetContext) {
        if (jobTargetContext == null || !Boolean.TRUE.equals(jobTargetContext.getJobTargeted())) {
            return "";
        }
        return PromptTemplates.load("interview/evaluation-targeted").formatted(buildJobTargetContextSummary(jobTargetContext));
    }

    private String buildJobTargetContextSummary(InterviewJobTargetContext jobTargetContext) {
        if (jobTargetContext == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (jobTargetContext.getJdText() != null && !jobTargetContext.getJdText().isBlank()) {
            // JD保留3000字符
            sb.append("- 目标岗位 JD：").append(trimPromptText(jobTargetContext.getJdText(), 3000)).append("\n");
        }

        String resumeText = resolveResumeTextForPrompt(jobTargetContext);
        if (resumeText != null && !resumeText.isBlank()) {
            String structuredResume = AiInputCompressor.toStructuredFormat(
                    resumeText,
                    AiInputCompressor.ContentType.RESUME
            );
            sb.append("- 简历结构化摘要：").append(trimPromptText(structuredResume, 4500)).append("\n");
        }

        if (jobTargetContext.getMatchedKeywords() != null && !jobTargetContext.getMatchedKeywords().isEmpty()) {
            sb.append("- 已匹配关键词：").append(String.join("、", jobTargetContext.getMatchedKeywords())).append("\n");
        }
        if (jobTargetContext.getMissingKeywords() != null && !jobTargetContext.getMissingKeywords().isEmpty()) {
            sb.append("- 缺失关键词：").append(String.join("、", jobTargetContext.getMissingKeywords())).append("\n");
        }
        if (jobTargetContext.getSuggestions() != null && !jobTargetContext.getSuggestions().isEmpty()) {
            sb.append("- 岗位优化建议：").append(String.join("；", jobTargetContext.getSuggestions())).append("\n");
        }
        return sb.toString().trim();
    }

    /**
     * 解析当前上下文里的简历文本。
     * 说明：部分旧会话只存了 resumeTaskId，没有把 resumeText 一并带入，因此这里要做一次数据库兜底。
     */
    private String resolveResumeTextForPrompt(InterviewJobTargetContext jobTargetContext) {
        if (jobTargetContext == null) {
            return "";
        }
        String resumeText = jobTargetContext.getResumeText();
        if ((resumeText == null || resumeText.isBlank()) && jobTargetContext.getResumeTaskId() != null) {
            try {
                ResumeDiagnosisTask resumeTask = resumeDiagnosisTaskMapper.selectOne(
                        new LambdaQueryWrapper<ResumeDiagnosisTask>()
                                // Prompt 兜底需要 resume_text，显式补回默认不加载的大字段。
                                .select(ResumeDiagnosisTask::getId, ResumeDiagnosisTask::getResumeText)
                                .eq(ResumeDiagnosisTask::getId, Long.parseLong(jobTargetContext.getResumeTaskId()))
                                .last("limit 1"));
                if (resumeTask != null && resumeTask.getResumeText() != null
                        && !resumeTask.getResumeText().isBlank()) {
                    resumeText = resumeTask.getResumeText();
                    log.info("从数据库加载简历文本，resumeTaskId: {}", jobTargetContext.getResumeTaskId());
                }
            } catch (Exception e) {
                log.warn("加载简历文本失败，resumeTaskId: {}", jobTargetContext.getResumeTaskId(), e);
            }
        }
        if (resumeText == null || resumeText.isBlank()) {
            return "";
        }
        String cleaned = resumeText.replaceAll("[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]", "")
                .replace("\u0001", " ")
                .trim();
        jobTargetContext.setResumeText(cleaned);
        return cleaned;
    }

    /**
     * 判断本轮是否存在可用简历上下文。
     * 这里必须走统一兜底逻辑，避免 resumeTaskId 已存在但 prompt 仍误判成"无简历模式"。
     */
    private boolean hasResumeContext(InterviewJobTargetContext jobTargetContext) {
        return !resolveResumeTextForPrompt(jobTargetContext).isBlank();
    }

    private String trimPromptText(String text, int maxLength) {
        if (text == null) {
            return "";
        }
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (normalized.length() <= maxLength) {
            return normalized;
        }
        return normalized.substring(0, maxLength) + "...";
    }

    /**
     * 根据配置决定是否压缩面试历史对话
     *
     * @param history 原始历史对话列表
     * @param sessionId 面试会话 ID，同时作为摘要缓存键
     * @return 压缩后的对话列表（若压缩未启用则返回原文）
     *
     * 【逻辑说明】
     * 1. 若配置 compressionEnabled=false，直接返回原文（用于回滚或调试）
     * 2. 统计当前用户轮次，调用 InterviewContextCompressor 进行分层压缩
     * 3. 若发生压缩，记录压缩前后的 token 数差异，便于监控效果
     */
    private List<ChatMessageItem> compressHistoryIfEnabled(
            List<ChatMessageItem> history,
            String sessionId,
            Long userId,
            boolean fallbackToPlatform) {
        if (!tokenLimitConfig.isCompressionEnabled() || history == null || history.isEmpty()) {
            return history;
        }

        // 常规问答压缩继续沿用本次会话 AI 来源，避免摘要阶段因为缺少 userId 切回平台配置。
        return contextCompressor.compressHistory(history, history.size(), sessionId, userId, fallbackToPlatform);
    }

    private RuntimeAiConfig resolveRuntimeConfig() {
        return resolveRuntimeConfig(null, false);
    }

    private String runtimeLogTag(RuntimeAiConfig runtimeConfig) {
        if (runtimeConfig != null
                && UserAiConstants.BILLING_SOURCE_USER_CUSTOM.equals(runtimeConfig.source())) {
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

    private RuntimeAiConfig resolveRuntimeConfig(Long userId, boolean fallbackToPlatform) {
        ResolvedAiConfig userConfig = userAiConfigResolver == null
                ? null
                : userAiConfigResolver.resolve(userId, AiEngineConstants.BUSINESS_TYPE_INTERVIEW, fallbackToPlatform);
        if (userConfig != null) {
            // 命中用户自定义 interview/default 配置时，直接跳过平台配置和平台额度链路。
            return new RuntimeAiConfig(
                    userConfig.getProvider(),
                    userConfig.getModel(),
                    userConfig.getBaseUrl(),
                    getEndpointByProvider(userConfig.getProvider()),
                    userConfig.getApiKey(),
                    UserAiConstants.BILLING_SOURCE_USER_CUSTOM,
                    null,
                    "none",
                    userConfig.getConfigType()
            );
        }
        String fallbackProvider = trimToNull(provider);
        if (fallbackProvider == null) {
            fallbackProvider = "doubao";
        }
        fallbackProvider = fallbackProvider.toLowerCase(Locale.ROOT);
        String fallbackModel = trimToNull(model);
        String fallbackBaseUrl = resolveBaseUrl(fallbackProvider, configuredBaseUrl);
        String fallbackApiKey = getApiKey();

        String runtimeProvider = fallbackProvider;
        String runtimeModel = fallbackModel;
        String runtimeBaseUrl = fallbackBaseUrl;
        String runtimeApiKey = fallbackApiKey;
        String source = "application";
        Integer runtimeTimeoutMs = null;
        String runtimeThinkingMode = this.thinkingMode;

        SysAiEngineConfig activeConfig = null;
        try {
            activeConfig = sysAiEngineConfigService.getActiveByBusinessType(AiEngineConstants.BUSINESS_TYPE_INTERVIEW);
        } catch (Exception e) {
            log.warn("读取面试业务激活 AI 配置失败，回退本地配置: {}", e.getMessage());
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
                log.debug("[DEBUG] 从数据库读取到 apiKey, 长度: {}", dbApiKey.length());
            } else {
                log.warn("数据库 apiKey 为空，使用本地兜底");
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
            log.warn("[INTERVIEW] runtimeApiKey 仍为空，尝试从环境变量兜底获取");
            runtimeApiKey = getApiKey();
        }
        if (runtimeApiKey == null || runtimeApiKey.isBlank()) {
            throw new IllegalStateException("面试 AI 密钥不可用：数据库和管理端均无有效配置。"
                    + "请在管理端激活 AI 引擎配置，或设置环境变量 DOUBAO_API_KEY");
        }

        log.debug("[DEBUG] runtimeApiKey 最终状态: 长度={}", runtimeApiKey.length());

        return new RuntimeAiConfig(
                runtimeProvider,
                runtimeModel,
                runtimeBaseUrl,
                getEndpointByProvider(runtimeProvider),
                runtimeApiKey,
                source,
                runtimeTimeoutMs,
                runtimeThinkingMode,
                "platform"
        );
    }

    private String getEndpointByProvider(String providerType) {
        return switch (providerType) {
            case "ernie" -> "/chat/completions";
            default -> "/chat/completions";
        };
    }

    /**
     * 用户自定义 AI 失败不自动回落本地 Mock，必须让前端展示手动平台回退入口。
     */
    private void throwCustomAiFailure(RuntimeAiConfig runtimeConfig, Exception exception) {
        String message = exception == null || exception.getMessage() == null
                ? "自定义AI调用失败"
                : "自定义AI调用失败: " + exception.getMessage();
        throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, message);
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
            String configType
    ) {
    }

    private static class RequestBody {
        public String model;
        public List<Message> messages;
        public Integer max_tokens;
        public Thinking thinking;

        public RequestBody() {
        }
    }

    private static class StreamRequestBody {
        public String model;
        public List<Message> messages;
        public boolean stream = true;
        public Thinking thinking;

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
        public String content;

        public Message(String role, String content) {
            this.role = role;
            this.content = content;
        }
    }

    private static class ResponseBody {
        public List<Choice> choices;

        private static class Choice {
            public MessageContent message;

            private static class MessageContent {
                public String content;
            }
        }
    }

    private ResponseBody tryReadResponseBody(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readValue(rawText.trim(), ResponseBody.class);
        } catch (Exception ex) {
            log.warn("AI 响应 JSON 解析失败: {}", ex.getMessage());
            return null;
        }
    }

    /**
     * 根据 sessionId 获取最近的简历信息，用于普通面试携带简历上下文
     * 
     * @param sessionId 面试会话ID
     * @return InterviewJobTargetContext 包含简历文本等信息，如果未找到则返回null
     */
    private InterviewJobTargetContext getLatestResumeContext(String sessionId) {
        try {
            // 1. 先尝试通过 sessionId 查 mock_interview_job_target_record（岗位定向面试）
            MockInterviewJobTargetRecord latestRecord = mockInterviewJobTargetRecordMapper.selectOne(
                    new LambdaQueryWrapper<MockInterviewJobTargetRecord>()
                            .eq(MockInterviewJobTargetRecord::getSessionId, sessionId)
                            // 旧链路按 JD 判断岗位定向，必须读取 jd_text 快照。
                            .select(MockInterviewJobTargetRecord::getId,
                                    MockInterviewJobTargetRecord::getSessionId,
                                    MockInterviewJobTargetRecord::getResumeTaskId,
                                    MockInterviewJobTargetRecord::getJdText,
                                    MockInterviewJobTargetRecord::getCreateTime)
                            .orderByDesc(MockInterviewJobTargetRecord::getCreateTime)
                            .last("limit 1")
            );
            
            if (latestRecord != null && latestRecord.getResumeTaskId() != null) {
                // 根据 jdText 是否存在判断是否为岗位定向面试
                boolean isJobTargeted = latestRecord.getJdText() != null && !latestRecord.getJdText().isBlank();
                ResumeDiagnosisTask resumeTask = resumeDiagnosisTaskMapper.selectOne(
                        new LambdaQueryWrapper<ResumeDiagnosisTask>()
                                // 普通/岗位面试兜底上下文需要简历文本。
                                .select(ResumeDiagnosisTask::getId, ResumeDiagnosisTask::getResumeText)
                                .eq(ResumeDiagnosisTask::getId, latestRecord.getResumeTaskId())
                                .last("limit 1"));
                if (resumeTask != null && resumeTask.getResumeText() != null && !resumeTask.getResumeText().isBlank()) {
                    log.debug("通过岗位定向记录找到简历，sessionId: {}, resumeTaskId: {}, jobTargeted: {}",
                            sessionId, resumeTask.getId(), isJobTargeted);
                    return InterviewJobTargetContext.builder()
                            .resumeTaskId(String.valueOf(resumeTask.getId()))
                            .resumeText(resumeTask.getResumeText())
                            .jobTargeted(isJobTargeted)
                            .build();
                }
            }
            
            // 2. Fallback: 通过 sessionId 查 interview_session 获取 userId，然后查最近的 resume_diagnosis_task
            InterviewSession session = interviewSessionMapper.selectOne(
                    new LambdaQueryWrapper<InterviewSession>()
                            .eq(InterviewSession::getSessionId, sessionId)
                            .last("limit 1")
            );
            
            if (session == null || session.getUserId() == null) {
                log.debug("未找到面试会话或userId为空，sessionId: {}", sessionId);
                return null;
            }
            
            // 3. 通过 userId 查最近的 resume_diagnosis_task
            ResumeDiagnosisTask resumeTask = resumeDiagnosisTaskMapper.selectOne(
                    new LambdaQueryWrapper<ResumeDiagnosisTask>()
                            .eq(ResumeDiagnosisTask::getUserId, session.getUserId())
                            .select(ResumeDiagnosisTask::getId, ResumeDiagnosisTask::getUserId,
                                    ResumeDiagnosisTask::getResumeText, ResumeDiagnosisTask::getCreateTime)
                            .orderByDesc(ResumeDiagnosisTask::getCreateTime)
                            .last("limit 1")
            );
            
            if (resumeTask == null || resumeTask.getResumeText() == null || resumeTask.getResumeText().isBlank()) {
                log.debug("未找到简历任务或简历文本为空，userId: {}", session.getUserId());
                return null;
            }
            
            log.info("通过userId找到最近简历，sessionId: {}, userId: {}, resumeTaskId: {}", 
                    sessionId, session.getUserId(), resumeTask.getId());
            
            // 构造InterviewJobTargetContext（普通面试只携带简历信息，不携带JD）
            return InterviewJobTargetContext.builder()
                    .resumeTaskId(String.valueOf(resumeTask.getId()))
                    .resumeText(resumeTask.getResumeText())
                    .jobTargeted(Boolean.FALSE)  // 普通面试不启用岗位定向
                    .build();
        } catch (Exception e) {
            log.warn("获取最近简历信息失败，sessionId: {}", sessionId, e);
            return null;
        }
    }
}
