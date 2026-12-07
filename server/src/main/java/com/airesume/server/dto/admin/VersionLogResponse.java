package com.airesume.server.dto.admin;

import com.airesume.server.entity.SysVersionLog;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class VersionLogResponse {

    private Long id;
    private String version;
    private String title;
    private String content;
    private String type;
    private String typeDesc;
    private Integer status;
    private String statusDesc;
    private LocalDateTime publishedAt;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    public static VersionLogResponse published(SysVersionLog entity) {
        return from(entity, true);
    }

    public static VersionLogResponse forAdmin(SysVersionLog entity) {
        return from(entity, false);
    }

    private static VersionLogResponse from(SysVersionLog entity, boolean publishedOnly) {
        return VersionLogResponse.builder()
                .id(entity.getId())
                .version(entity.getVersion())
                .title(entity.getTitle())
                .content(entity.getContent())
                .type(entity.getType())
                .typeDesc(typeDescription(entity.getType()))
                .status(entity.getStatus())
                .statusDesc(publishedOnly || entity.getStatus() == 1 ? "已发布" : "草稿")
                .publishedAt(entity.getPublishedAt())
                .createTime(entity.getCreateTime())
                .updateTime(entity.getUpdateTime())
                .build();
    }

    private static String typeDescription(String type) {
        return switch (type) {
            case "major" -> "大版本";
            case "minor" -> "小版本";
            case "patch" -> "修补";
            default -> "未知";
        };
    }
}
