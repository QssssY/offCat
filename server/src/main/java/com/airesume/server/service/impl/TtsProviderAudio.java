package com.airesume.server.service.impl;

import static com.airesume.server.util.TextNormalizeUtil.trimToNull;

import com.airesume.server.common.exception.BusinessException;
import com.airesume.server.common.result.ResultCode;
import com.airesume.server.dto.user.TtsAudioResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;

/** 请求体、音频解码及下载格式由各 TTS 提供商的协议决定。 */
final class TtsProviderAudio {

    private TtsProviderAudio() {}

    static Map<String, Object> buildGeminiRequestBody(String voiceId, String text) {
        Map<String, Object> prebuiltVoiceConfig = new LinkedHashMap<>();
        prebuiltVoiceConfig.put("voiceName", voiceId);
        Map<String, Object> voiceConfig = new LinkedHashMap<>();
        voiceConfig.put("prebuiltVoiceConfig", prebuiltVoiceConfig);
        Map<String, Object> speechConfig = new LinkedHashMap<>();
        speechConfig.put("voiceConfig", voiceConfig);
        Map<String, Object> generationConfig = new LinkedHashMap<>();
        generationConfig.put("responseModalities", List.of("AUDIO"));
        generationConfig.put("speechConfig", speechConfig);
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("text", text);
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("parts", List.of(part));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contents", List.of(content));
        body.put("generationConfig", generationConfig);
        return body;
    }

    static Map<String, Object> buildMiniMaxRequestBody(String model, String voiceId, String text) {
        Map<String, Object> voiceSetting = new LinkedHashMap<>();
        voiceSetting.put("voice_id", voiceId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("text", text);
        body.put("voice_setting", voiceSetting);
        return body;
    }

    static Map<String, Object> buildXaiRequestBody(String voiceId, String text) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("input", text);
        body.put("voice", voiceId);
        return body;
    }

    static Map<String, Object> buildQwenRequestBody(String model, String voiceId, String text) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("text", text);
        input.put("voice", voiceId);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("input", input);
        return body;
    }

    static TtsAudioResult decodeGeminiAudioResult(ObjectMapper objectMapper, String responseJson) {
        try {
            JsonNode inlineData = objectMapper.readTree(responseJson).path("candidates").path(0)
                    .path("content").path("parts").path(0).path("inlineData");
            String mimeType = inlineData.path("mimeType").asText("");
            String audioData = trimToNull(inlineData.path("data").asText(null));
            if (audioData == null) {
                throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 响应中未找到音频数据");
            }
            byte[] audioBytes = Base64.getDecoder().decode(audioData);
            if (audioBytes.length == 0) {
                throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 返回音频为空");
            }
            if (mimeType.toLowerCase().startsWith("audio/l16")) {
                return TtsAudioResult.of(wrapPcmAsWav(audioBytes, 24000, 1, 16), "audio/wav");
            }
            return TtsAudioResult.of(audioBytes, mimeType.isBlank() ? "audio/mpeg" : mimeType);
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 响应中未找到有效音频数据");
        }
    }

    static byte[] decodeMiniMaxAudio(ObjectMapper objectMapper, String responseJson) {
        try {
            String hexAudio = trimToNull(objectMapper.readTree(responseJson).path("data").path("audio").asText(null));
            if (hexAudio == null || hexAudio.length() % 2 != 0) {
                throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 响应中未找到音频数据");
            }
            byte[] audioBytes = new byte[hexAudio.length() / 2];
            for (int i = 0; i < audioBytes.length; i++) {
                int index = i * 2;
                audioBytes[i] = (byte) Integer.parseInt(hexAudio.substring(index, index + 2), 16);
            }
            if (audioBytes.length == 0) {
                throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 返回音频为空");
            }
            return audioBytes;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 响应中未找到有效音频数据");
        }
    }

    static String extractQwenAudioUrl(ObjectMapper objectMapper, String responseJson) {
        try {
            String audioUrl = trimToNull(objectMapper.readTree(responseJson)
                    .path("output").path("audio").path("url").asText(null));
            if (audioUrl == null) {
                throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 响应中未找到音频地址");
            }
            return audioUrl;
        } catch (BusinessException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 响应中未找到有效音频地址");
        }
    }

    static boolean isTrustedQwenAudioUrl(String audioUrl) {
        try {
            URI uri = URI.create(audioUrl);
            String host = uri.getHost();
            String scheme = uri.getScheme();
            String normalizedHost = host == null ? "" : host.toLowerCase(java.util.Locale.ROOT);
            return ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && normalizedHost.matches(".+\\.oss-[a-z0-9-]+\\.aliyuncs\\.com");
        } catch (Exception ex) {
            return false;
        }
    }

    static String resolveDownloadedAudioContentType(MediaType responseContentType, String audioUrl) {
        if (responseContentType != null) {
            return responseContentType.toString();
        }
        String path = URI.create(audioUrl).getPath();
        String lowerPath = path == null ? "" : path.toLowerCase(java.util.Locale.ROOT);
        if (lowerPath.endsWith(".wav")) {
            return "audio/wav";
        }
        return "audio/mpeg";
    }

    private static byte[] wrapPcmAsWav(byte[] pcmBytes, int sampleRate, int channels, int bitsPerSample) {
        int byteRate = sampleRate * channels * bitsPerSample / 8;
        int blockAlign = channels * bitsPerSample / 8;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(44 + pcmBytes.length);
            writeAscii(out, "RIFF");
            writeLittleEndianInt(out, 36 + pcmBytes.length);
            writeAscii(out, "WAVE");
            writeAscii(out, "fmt ");
            writeLittleEndianInt(out, 16);
            writeLittleEndianShort(out, 1);
            writeLittleEndianShort(out, channels);
            writeLittleEndianInt(out, sampleRate);
            writeLittleEndianInt(out, byteRate);
            writeLittleEndianShort(out, blockAlign);
            writeLittleEndianShort(out, bitsPerSample);
            writeAscii(out, "data");
            writeLittleEndianInt(out, pcmBytes.length);
            out.writeBytes(pcmBytes);
            return out.toByteArray();
        } catch (Exception ex) {
            throw new BusinessException(ResultCode.CUSTOM_AI_CALL_FAILED, "TTS 音频封装失败");
        }
    }

    private static void writeAscii(ByteArrayOutputStream out, String value) {
        out.writeBytes(value.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    private static void writeLittleEndianInt(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
        out.write((value >> 16) & 0xff);
        out.write((value >> 24) & 0xff);
    }

    private static void writeLittleEndianShort(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff);
        out.write((value >> 8) & 0xff);
    }

}
