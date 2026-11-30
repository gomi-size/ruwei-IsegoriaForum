package com.ruwei.component.notification.event;

import com.ruwei.domain.dto.CommentPushMessage;
import lombok.Getter;
import org.springframework.context.ApplicationEvent;

/**
 * 评论区实时广播事件：评论新增或删除落库后发布，
 * 在事务 {@code AFTER_COMMIT} 后由 {@link com.ruwei.component.notification.listener.CommentBroadcastEventListener}
 * 异步推送到帖子评论频道 {@code /topic/post/{postCode}/comments}。
 */
@Getter
public class CommentBroadcastEvent extends ApplicationEvent {

    /** 帖子对外编码（用于拼接 STOMP topic 路由） */
    private final String postCode;

    /** 推送给订阅端的消息载荷 */
    private final CommentPushMessage payload;

    public CommentBroadcastEvent(Object source, String postCode, CommentPushMessage payload) {
        super(source);
        this.postCode = postCode;
        this.payload = payload;
    }
}