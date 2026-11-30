package com.ruwei.domain.dto;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.ruwei.domain.vo.CommentVO;
import lombok.Data;

import java.io.Serializable;

/**
 * 帖子评论区 WebSocket(STOMP) 实时广播消息体。
 *
 * <p>推送目的地：{@code /topic/post/{postCode}/comments}。
 * 支持新增评论/回复（{@link #ACTION_CREATE}）与删除评论（{@link #ACTION_DELETE}）两类事件，
 * 前端收到后按 {@code comment.id} 去重（发表者本人会同时收到 HTTP 返回与 WS 广播）。</p>
 */
@Data
public class CommentPushMessage implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 动作常量：新增一级评论或二级回复 */
    public static final String ACTION_CREATE = "CREATE";

    /** 动作常量：删除一级评论（含级联子树）或二级回复 */
    public static final String ACTION_DELETE = "DELETE";

    /**
     * 事件类型：{@code CREATE} / {@code DELETE}
     */
    private String action;

    /**
     * 所属帖子对外编码（与订阅 topic 一致）
     */
    private String postCode;

    /**
     * 变更后帖子的最新总评论数（用于前端直接同步评论总数，级联删楼时避免自行推算出错）
     */
    private Integer postCommentCount;

    /**
     * 新创建的评论对象（仅 {@code CREATE} 时有值，{@code DELETE} 时为 null；
     * 广播为公共视图，{@code isLiked} 固定为 false）
     */
    private CommentVO comment;

    /**
     * 被删除的评论内部 id（仅 {@code DELETE} 时有值）
     */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long deletedCommentId;

    /**
     * 所属顶层父评论 id（{@code 0} = 一级评论；{@code >0} = 某一级评论下的二级回复）
     */
    @JsonSerialize(using = ToStringSerializer.class)
    private Long parentId;

    /**
     * 二级回复新增或删除后，父评论的最新子回复数（一级评论操作时为 null）
     */
    private Integer parentReplyCount;

    /**
     * 服务端推送毫秒时间戳
     */
    private Long timestamp;
}