package com.airesume.server.controller;

import com.airesume.server.common.result.PageResult;
import com.airesume.server.common.result.Result;
import com.airesume.server.common.constants.InterviewConstants;
import com.airesume.server.common.constants.AiEngineConstants;
import com.airesume.server.common.constants.UserAiConstants;
import com.airesume.server.dto.interview.CreateSessionRequest;
import com.airesume.server.dto.interview.InterviewHistoryResponse;
import com.airesume.server.dto.interview.InterviewJobRoleResponse;
import com.airesume.server.dto.interview.InterviewJobTargetContext;
import com.airesume.server.dto.interview.InterviewSessionResponse;
import com.airesume.server.dto.interview.InterviewSessionStatusResponse;
import com.airesume.server.dto.interview.SendMessageRequest;
import com.airesume.server.dto.interview.SendMessageResponse;
import com.airesume.server.dto.interview.SttCapabilityResponse;
import com.airesume.server.dto.interview.SttTranscriptionResponse;
import com.airesume.server.dto.interview.TtsCapabilityResponse;
import com.airesume.server.dto.interview.TtsSpeechRequest;
import com.airesume.server.dto.user.DataCleanupResponse;
import com.airesume.server.dto.user.ResolvedTtsConfig;
import com.airesume.server.dto.user.TtsAudioResult;
import com.airesume.server.entity.InterviewChatLog;
import com.airesume.server.entity.InterviewSession;
import com.airesume.server.entity.SysJobRole;
import com.airesume.server.service.InterviewAiService;
import com.airesume.server.service.InterviewService;
import com.airesume.server.service.InterviewSttService;
import com.airesume.server.service.MockInterviewJobTargetService;
import com.airesume.server.service.SysJobRoleService;
import com.airesume.server.service.UserAiConfigResolver;
import com.airesume.server.service.UserAiUsageLimitService;
import com.airesume.server.service.UserTtsSpeechService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscription;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;

import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 模拟面试控制器。
 */
@RestController
@Validated
@RequestMapping("/api/interview")
@RequiredArgsConstructor
@Slf4j
public class InterviewController {

    private final InterviewService interviewService;
    private final InterviewAiService interviewAiService;
    private final SysJobRoleService sysJobRoleService;
    private final MockInterviewJobTargetService mockInterviewJobTargetService;
    private final UserAiConfigResolver userAiConfigResolver;
    private final UserAiUsageLimitService userAiUsageLimitService;
    private final UserTtsSpeechService userTtsSpeechService;
    private final InterviewSttService interviewSttService;
    @Qualifier("aiAsyncExecutor")
    private final Executor aiAsyncExecutor;

    /**
     * 查询当前启用的面试岗位选项。
     */
    @GetMapping("/job-roles")
    public Result<List<InterviewJobRoleResponse>> getJobRoles() {
        List<InterviewJobRoleResponse> responses = sysJobRoleService.listActiveOrdered().stream()
                .map(this::buildInterviewJobRoleResponse)
                .toList();
        return Result.success(responses);
    }

    /**
     * 创建面试会话。
     */
    @PostMapping("/session")
    public Result<InterviewSessionResponse> createSession(
            @RequestBody @Validated CreateSessionRequest request,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("创建面试会话, userId: {}, 岗位: {}, 难度: {}, 模式: {}, feedbackMode: {}",
                userId, request.getJobRole(), request.getDifficulty(), request.getInterviewMode(), request.getFeedbackMode());
        InterviewSessionResponse response = interviewService.createSession(userId, request);
        return Result.success(response);
    }

    /**
     * 发送消息并通过 SSE 返回流式回复。
     */
    @PostMapping("/session/{sessionId}/message/stream")
    public ResponseBodyEmitter streamMessage(
            @PathVariable String sessionId,
            @RequestBody @Validated SendMessageRequest request,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("收到流式消息请求, userId: {}, sessionId: {}, requestFeedbackMode: {}",
                userId, sessionId, request.getFeedbackMode());

        ResponseBodyEmitter emitter = new ResponseBodyEmitter(120_000L);
        AtomicBoolean streamClosed = new AtomicBoolean(false);
        AtomicBoolean done = new AtomicBoolean(false);
        AtomicBoolean customAiCounted = new AtomicBoolean(false);
        AtomicReference<Subscription> subscriptionRef = new AtomicReference<>();
        // Keep lifecycle callbacks and publisher cancellation on the same stream state.
        interviewService.attachStreamLifecycleCallbacks(sessionId, emitter, streamClosed, done, subscriptionRef);

        Authentication authenticationForThread = authentication;
        aiAsyncExecutor.execute(() -> {
            try {
                if (authenticationForThread != null) {
                    SecurityContextHolder.getContext().setAuthentication(authenticationForThread);
                }
                if (shouldSkipClosedStream(sessionId, streamClosed)) {
                    return;
                }

                // 加载 session 一次，后续全部复用（替代原来 4 次重复查询）
                InterviewSession session = interviewService.getSessionByOwnerOrThrow(sessionId, userId);
                interviewService.assertSessionInProgress(session);

                StringBuilder fullReply = new StringBuilder();
                List<InterviewChatLog> chatLogs = interviewService.getChatLogsForStream(session);
                if (shouldSkipClosedStream(sessionId, streamClosed)) {
                    return;
                }

                List<InterviewAiService.ChatMessageItem> history = chatLogs == null
                        ? List.of()
                        : chatLogs.stream()
                        .map(log -> new InterviewAiService.ChatMessageItem(log.getMessageRole(), log.getContent()))
                        .toList();

                interviewService.validateSessionForStream(session);
                if (shouldSkipClosedStream(sessionId, streamClosed)) {
                    return;
                }

                String jobRoleCode = session.getJobRoleCode();
                String jobRole = session.getJobRole();
                Integer difficulty = session.getDifficulty();
                String interviewMode = session.getInterviewMode();
                Integer interactionType = interviewService.resolveInteractionType(session.getInteractionType());
                InterviewJobTargetContext jobTargetContext =
                        mockInterviewJobTargetService.getSessionContext(userId, sessionId);
                if (jobTargetContext == null
                        || (!Boolean.TRUE.equals(jobTargetContext.getJobTargeted())
                        && (jobTargetContext.getResumeText() == null || jobTargetContext.getResumeText().isBlank()))) {
                    jobTargetContext = mockInterviewJobTargetService.resolveLatestResumeContext(userId);
                }
                String resolvedFeedbackMode = interviewService.resolveFeedbackMode(request.getFeedbackMode(), session);
                log.info("流式面试消息配置解析完成, sessionId: {}, requestFeedbackMode: {}, sessionFeedbackMode: {}, resolvedFeedbackMode: {}",
                        sessionId, request.getFeedbackMode(), session.getFeedbackMode(), resolvedFeedbackMode);

                boolean requestFallbackToPlatform = Boolean.TRUE.equals(request.getFallbackToPlatform());
                boolean effectiveFallbackToPlatform =
                        interviewService.resolveEffectiveFallbackToPlatform(session, requestFallbackToPlatform);
                boolean useCustomAi = userAiConfigResolver.resolve(
                        userId, AiEngineConstants.BUSINESS_TYPE_INTERVIEW, effectiveFallbackToPlatform) != null;
                if (useCustomAi) {
                    userAiUsageLimitService.checkAndIncrement(userId, UserAiConstants.USAGE_TYPE_INTERVIEW_MESSAGE);
                    customAiCounted.set(true);
                } else {
                    interviewService.chargePlatformFallbackQuotaIfNeeded(session, requestFallbackToPlatform);
                }

                // 平台 fallback 额度校验和扣减必须先完成，再保存用户消息，避免额度不足时留下无回复的半截会话。
                interviewService.saveUserMessage(session, request.getContent());
                if (shouldSkipClosedStream(sessionId, streamClosed)) {
                    return;
                }

                Publisher<String> publisher = interviewAiService.generateReplyStream(
                        sessionId,
                        history,
                        request.getContent(),
                        jobRoleCode,
                        jobRole,
                        difficulty,
                        jobTargetContext,
                        resolvedFeedbackMode,
                        interviewMode,
                        interactionType,
                        userId,
                        effectiveFallbackToPlatform
                );
                interviewService.subscribeAndWriteStream(
                        sessionId, emitter, publisher, fullReply, streamClosed, done, subscriptionRef,
                        () -> {
                            if (customAiCounted.compareAndSet(true, false)) {
                                userAiUsageLimitService.rollback(userId, UserAiConstants.USAGE_TYPE_INTERVIEW_MESSAGE);
                            }
                        });
            } catch (Exception e) {
                if (customAiCounted.compareAndSet(true, false)) {
                    userAiUsageLimitService.rollback(userId, UserAiConstants.USAGE_TYPE_INTERVIEW_MESSAGE);
                }
                if (!streamClosed.get()) {
                    log.error("流式处理异常, sessionId: {}", sessionId, e);
                    try {
                        emitter.send("event: error\ndata: 系统异常，请稍后重试\n\n");
                    } catch (Exception sendError) {
                        log.error("发送流式错误事件失败, sessionId: {}", sessionId, sendError);
                    }
                    try {
                        emitter.completeWithError(e);
                    } catch (Exception completeError) {
                        log.error("关闭流式连接失败, sessionId: {}", sessionId, completeError);
                    }
                }
            } finally {
                SecurityContextHolder.clearContext();
            }
        });

        return emitter;
    }

    /**
     * 发送消息。
     */
    @PostMapping("/session/{sessionId}/message")
    public Result<SendMessageResponse> sendMessage(
            @PathVariable String sessionId,
            @RequestBody @Validated SendMessageRequest request,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("发送消息, userId: {}, sessionId: {}, requestFeedbackMode: {}",
                userId, sessionId, request.getFeedbackMode());
        SendMessageResponse response = interviewService.sendMessage(userId, sessionId, request);
        return Result.success(response);
    }

    /**
     * 获取会话详情。
     */
    @GetMapping("/session/{sessionId}")
    public Result<InterviewSessionResponse> getSessionDetail(
            @PathVariable String sessionId,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("获取会话详情, userId: {}, sessionId: {}", userId, sessionId);
        InterviewSessionResponse response = interviewService.getSessionDetail(userId, sessionId);
        return Result.success(response);
    }

    /**
     * 获取会话轻量状态。
     */
    @GetMapping("/session/{sessionId}/status")
    public Result<InterviewSessionStatusResponse> getSessionStatus(
            @PathVariable String sessionId,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.debug("获取会话轻量状态, userId: {}, sessionId: {}", userId, sessionId);
        InterviewSessionStatusResponse response = interviewService.getSessionStatus(userId, sessionId);
        return Result.success(response);
    }

    /**
     * 查询当前语音面试是否可使用用户自定义云端 TTS。
     */
    @GetMapping("/session/{sessionId}/tts-capability")
    public Result<TtsCapabilityResponse> getTtsCapability(
            @PathVariable String sessionId,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        InterviewSession session = interviewService.getSessionByOwnerOrThrow(sessionId, userId);
        if (!isVoiceSession(session)) {
            return Result.success(TtsCapabilityResponse.builder()
                    .available(false)
                    .engine("browser")
                    .systemTtsAvailable(false)
                    .build());
        }
        ResolvedTtsConfig config = userTtsSpeechService.resolveInterviewTtsConfig(userId);
        boolean systemTtsAvailable = userTtsSpeechService.hasSystemTtsConfig();
        return Result.success(TtsCapabilityResponse.builder()
                .available(config != null)
                .engine(resolveTtsCapabilityEngine(config))
                .configType(config == null ? null : config.getConfigType())
                .systemTtsAvailable(systemTtsAvailable)
                .build());
    }

    /**
     * 使用云端 TTS 合成语音面试播报音频，按 Provider 返回真实音频媒体类型。
     */
    @PostMapping(value = "/session/{sessionId}/tts")
    public ResponseEntity<byte[]> synthesizeTts(
            @PathVariable String sessionId,
            @Valid @RequestBody TtsSpeechRequest request,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        InterviewSession session = interviewService.getSessionByOwnerOrThrow(sessionId, userId);
        interviewService.assertSessionInProgress(session);
        if (!isVoiceSession(session)) {
            throw new com.airesume.server.common.exception.BusinessException("文字面试不支持云端 TTS 播报");
        }
        TtsAudioResult audio = userTtsSpeechService.synthesizeInterviewSpeechAudio(
                userId, request.getText(), request.getVoiceId());
        return ResponseEntity.ok()
                .contentType(MediaType.valueOf(audio.getContentType()))
                .cacheControl(CacheControl.noStore())
                .body(audio.getAudioBytes());
    }

    /**
     * 查询当前语音面试是否可使用云端语音识别兜底。
     * <p>
     * 只在浏览器 Web Speech 不可用时前端才会走云端识别；此接口让前端提前得知云端兜底是否可用，
     * 未配置时前端保持“浏览器识别失败即降级手动输入”的现状。
     */
    @GetMapping("/session/{sessionId}/stt-capability")
    public Result<SttCapabilityResponse> getSttCapability(
            @PathVariable String sessionId,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        InterviewSession session = interviewService.getSessionByOwnerOrThrow(sessionId, userId);
        boolean available = isVoiceSession(session) && interviewSttService.isCloudSttAvailable();
        return Result.success(SttCapabilityResponse.builder()
                .available(available)
                .build());
    }

    /**
     * 云端语音识别：接收前端上传的单段音频，返回识别文本。
     * <p>
     * 仅服务语音面试语音输入兜底。音频通过 multipart 上传，避免 base64 膨胀。
     */
    @PostMapping(value = "/session/{sessionId}/stt", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Result<SttTranscriptionResponse> transcribeStt(
            @PathVariable String sessionId,
            @RequestParam("audio") MultipartFile audio,
            @RequestParam(value = "language", required = false) String language,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        InterviewSession session = interviewService.getSessionByOwnerOrThrow(sessionId, userId);
        interviewService.assertSessionInProgress(session);
        if (!isVoiceSession(session)) {
            throw new com.airesume.server.common.exception.BusinessException("文字面试不支持云端语音识别");
        }
        String text = interviewSttService.transcribe(audio, language);
        return Result.success(SttTranscriptionResponse.builder()
                .text(text)
                .build());
    }

    /**
     * 结束面试。
     */
    @PostMapping("/session/{sessionId}/end")
    public Result<Void> endSession(
            @PathVariable String sessionId,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("结束面试, userId: {}, sessionId: {}", userId, sessionId);
        interviewService.endSession(userId, sessionId);
        return Result.success();
    }

    @PostMapping("/session/{sessionId}/report/retry")
    public Result<Void> retryReport(@PathVariable String sessionId, Authentication authentication) {
        interviewService.retryFailedReport((Long) authentication.getPrincipal(), sessionId);
        return Result.success();
    }

    /**
     * 获取分页历史记录。
     */
    @GetMapping("/history")
    public Result<PageResult<InterviewHistoryResponse>> getHistory(
            @RequestParam(defaultValue = "1") @Min(1) Integer pageNum,
            @RequestParam(defaultValue = "5") @Min(1) @Max(value = 100, message = "每页最多 100 条") Integer pageSize,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("获取面试历史, userId: {}, pageNum: {}, pageSize: {}", userId, pageNum, pageSize);
        PageResult<InterviewHistoryResponse> result = interviewService.getHistory(userId, pageNum, pageSize);
        return Result.success(result);
    }

    /**
     * 清理当前用户的全部面试历史。
     */
    @DeleteMapping("/history")
    public Result<DataCleanupResponse> clearHistory(Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("清理面试历史, userId: {}", userId);
        int deletedCount = interviewService.clearHistory(userId);
        return Result.success(new DataCleanupResponse(deletedCount));
    }

    /**
     * 删除单条面试会话记录。
     */
    @DeleteMapping("/history/{sessionId}")
    public Result<Boolean> deleteSession(
            @PathVariable String sessionId,
            Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.info("删除面试会话, userId: {}, sessionId: {}", userId, sessionId);
        interviewService.deleteSession(userId, sessionId);
        return Result.success(true);
    }

    /**
     * 获取不分页历史记录，兼容旧版本。
     */
    @Deprecated
    @GetMapping("/history/all")
    public Result<List<InterviewHistoryResponse>> getAllHistory(Authentication authentication) {
        Long userId = (Long) authentication.getPrincipal();
        log.warn("调用已废弃接口 GET /api/interview/history/all, userId: {}", userId);
        List<InterviewHistoryResponse> list = interviewService.getAllHistory(userId);
        if (list.size() > 100) {
            list = list.subList(0, 100);
        }
        return Result.success(list);
    }

    /**
     * 浏览器断开、超时或主动完成后，都要尽快终止后续 AI 链路。
     * 该控制层只在异步任务里读取 streamClosed 决定是否跳过剩余处理；
     * onTimeout/onCompletion/onError 的注册已交给 InterviewService#attachStreamLifecycleCallbacks 独家管理，
     * 避免 ResponseBodyEmitter "每类回调只保留最后一次注册" 的特性导致回调被覆盖。
     */
    private boolean shouldSkipClosedStream(String sessionId, AtomicBoolean streamClosed) {
        if (!streamClosed.get()) {
            return false;
        }
        log.info("流式面试连接已关闭，跳过剩余处理, sessionId: {}", sessionId);
        return true;
    }

    private boolean isVoiceSession(InterviewSession session) {
        return interviewService.resolveInteractionType(session.getInteractionType()) == InterviewConstants.INTERACTION_TYPE_VOICE;
    }

    private String resolveTtsCapabilityEngine(ResolvedTtsConfig config) {
        if (config == null) {
            return "browser";
        }
        String source = config.getSource();
        if ("system".equals(source)) {
            return "system";
        }
        // 内置 EdgeTTS 兜底既非用户自定义也非系统配置，单独标记为 builtin，前端按通用云端 TTS 展示。
        if ("builtin".equals(source)) {
            return "builtin";
        }
        return "user_custom";
    }

    private InterviewJobRoleResponse buildInterviewJobRoleResponse(SysJobRole jobRole) {
        return InterviewJobRoleResponse.builder()
                .roleCode(jobRole.getRoleCode())
                .roleName(jobRole.getRoleName())
                .interviewTag(jobRole.getInterviewTag())
                .tagType(jobRole.getTagType())
                .build();
    }
}
