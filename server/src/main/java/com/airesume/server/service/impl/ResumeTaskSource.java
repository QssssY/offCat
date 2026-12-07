package com.airesume.server.service.impl;

import com.airesume.server.common.exception.BusinessException;
import com.airesume.server.entity.ResumeDiagnosisTask;
import com.airesume.server.mapper.ResumeDiagnosisTaskMapper;
import com.airesume.server.service.ResumeContentExtractor;
import com.airesume.server.service.resume.ResumeParseResult;
import com.airesume.server.util.TextNormalizeUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;

import java.util.Objects;

/** 岗位匹配和润色使用相同的任务权限与简历正文读取规则。 */
final class ResumeTaskSource {

    private ResumeTaskSource() {}

    static Long parseResumeTaskId(String resumeTaskId) {
        if (resumeTaskId == null || resumeTaskId.isBlank()) {
            throw new BusinessException("简历诊断任务 ID 不能为空");
        }
        try {
            return Long.parseLong(resumeTaskId);
        } catch (NumberFormatException e) {
            throw new BusinessException("简历诊断任务 ID 格式不正确");
        }
    }

    static ResumeDiagnosisTask loadOwnedTask(ResumeDiagnosisTaskMapper mapper, Long userId, Long resumeTaskId) {
        ResumeDiagnosisTask task = mapper.selectOne(new LambdaQueryWrapper<ResumeDiagnosisTask>()
                // 显式加载默认查询中省略的简历缓存字段。
                .select(ResumeDiagnosisTask::getId, ResumeDiagnosisTask::getUserId,
                        ResumeDiagnosisTask::getFileUrl, ResumeDiagnosisTask::getResumeText,
                        ResumeDiagnosisTask::getParseMode, ResumeDiagnosisTask::getParseMessage,
                        ResumeDiagnosisTask::getIsDeleted)
                .eq(ResumeDiagnosisTask::getId, resumeTaskId)
                .last("limit 1"));
        if (task == null) {
            throw new BusinessException("简历诊断任务不存在");
        }
        if (!Objects.equals(task.getUserId(), userId)) {
            throw new BusinessException("无权访问该简历诊断任务");
        }
        return task;
    }

    /** 正文优先级：请求文本、任务缓存、文件解析。仅文件解析需要回写。 */
    static String resolveResumeText(ResumeDiagnosisTask task, String requestResumeText,
                                    ResumeContentExtractor extractor, ResumeDiagnosisTaskMapper mapper) {
        String resumeText = TextNormalizeUtil.normalizeText(requestResumeText);
        if (!resumeText.isBlank()) {
            return resumeText;
        }

        resumeText = TextNormalizeUtil.normalizeText(task.getResumeText());
        if (!resumeText.isBlank()) {
            return resumeText;
        }

        if (task.getFileUrl() == null || task.getFileUrl().isBlank()) {
            throw new BusinessException("简历文件不存在，无法解析");
        }

        ResumeParseResult parseResult = extractor.extract(task.getFileUrl());
        task.setResumeText(parseResult.getText());
        task.setParseMode(parseResult.getParseMode());
        task.setParseMessage(parseResult.getParseMessage());
        mapper.updateById(task);
        return TextNormalizeUtil.normalizeText(parseResult.getText());
    }
}
