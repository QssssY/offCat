package com.airesume.server.service;

import com.airesume.server.common.constants.InterviewConstants;
import com.airesume.server.service.InterviewAiService.ChatMessageItem;

import java.util.List;
import java.util.regex.Pattern;

public record InterviewTurnPolicy(int round, int consecutiveNonAnswers) {
    public static final String END_SIGNAL = "[[END_INTERVIEW]]";
    private static final String SINGLE_END_SIGNAL = "[END_INTERVIEW]";
    public static final int MIN_ROUNDS = 5;
    public static final int NON_ANSWER_LIMIT = 3;
    private static final Pattern EXPLICIT_NON_ANSWER = Pattern.compile(
            "(?iu)\\s*(?:不知道|不会|不清楚|不知道怎么回答|不知道怎么答|随便|idk|i don['’]?t know|[哈呵]{2,})[\\s。！？!?.,，]*");
    // 兼容模型直接说出旧模板的结束语，仅接受独立的告别句，避免将预告或引用当作结束。
    private static final Pattern CLOSING_SENTENCE = Pattern.compile(
            "(?i)(?:^|[。！？!\\n]\\s*)(?:好的[，,。]\\s*)?(?:"
            + "(?:今天|本次|这次)的?面试(?:就到这里|到此结束|结束了)"
            + "(?:[，,。]\\s*(?:感谢|谢谢)[你您]的(?:时间|参与|配合))?[。！.!]?"
            + "|(?:this concludes (?:our|the) interview|we'll end the interview here)"
            + "[.!]?(?:\\s*thank you for your time[.!]?)?)$");

    public static boolean isSpokenFarewell(String content) {
        return content != null && CLOSING_SENTENCE.matcher(content.stripTrailing()).find();
    }

    static String stripEndSignal(String content) {
        if (content == null) return null;
        String trimmed = content.stripTrailing();
        for (String marker : END_SIGNALS) {
            if (trimmed.endsWith(marker)) {
                return trimmed.substring(0, trimmed.length() - marker.length()).stripTrailing();
            }
        }
        return content;
    }

    private static final List<String> END_SIGNALS = List.of(END_SIGNAL, SINGLE_END_SIGNAL);

    // SSE 分块可能停在标记的任意字符。只暂存可能构成结尾标记的后缀。
    static int streamContentEnd(StringBuilder reply, int emitted, int textEnd) {
        int firstPossible = Math.max(emitted, textEnd - END_SIGNAL.length());
        for (int start = firstPossible; start < textEnd; start++) {
            if (reply.charAt(start) != '[') continue;
            String suffix = reply.substring(start, textEnd);
            if (END_SIGNAL.startsWith(suffix) || SINGLE_END_SIGNAL.startsWith(suffix)) {
                while (start > emitted && Character.isWhitespace(reply.charAt(start - 1))) start--;
                return start;
            }
        }
        return textEnd;
    }

    public static InterviewTurnPolicy assess(List<ChatMessageItem> history, String currentAnswer) {
        int round = 1;
        int streak = 0;
        String previousAnswer = null;
        // 只数已有面试官回复的历史轮次，断线重试留下的末条用户消息属于当前轮。
        if (history != null) {
            for (ChatMessageItem message : history) {
                if ("user".equalsIgnoreCase(message.role())) {
                    previousAnswer = message.content();
                } else if ("assistant".equalsIgnoreCase(message.role()) && previousAnswer != null) {
                    round++;
                    streak = isExplicitNonAnswer(previousAnswer) ? streak + 1 : 0;
                    previousAnswer = null;
                }
            }
        }
        return new InterviewTurnPolicy(round, isExplicitNonAnswer(currentAnswer) ? streak + 1 : 0);
    }

    private static boolean isExplicitNonAnswer(String answer) {
        return answer != null && EXPLICIT_NON_ANSWER.matcher(answer).matches();
    }

    public boolean shouldCloseForNonAnswers() {
        return round >= MIN_ROUNDS && consecutiveNonAnswers >= NON_ANSWER_LIMIT;
    }

    public static String closingMessage(String interviewMode) {
        return InterviewConstants.MODE_FOREIGN_INTERVIEWER.equals(interviewMode)
                ? "We'll end the interview here. Thank you for your time."
                : "今天的面试就到这里，感谢你的时间。";
    }
}
