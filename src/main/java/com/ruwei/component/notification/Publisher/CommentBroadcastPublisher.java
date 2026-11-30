package com.ruwei.component.notification.Publisher;

import com.ruwei.domain.dto.CommentPushMessage;

/**
 * 评论区实时广播发布抽象：将评论变更事件推送给订阅了指定帖子的所有在线客户端。
 *
 * <p>单机部署使用 STOMP SimpleBroker（{@link LocalCommentBroadcastPublisher}）；
 * 后续若横向扩展多实例，仅需替换为 Redis Pub/Sub 或 MQ 广播实现，业务层零改动。</p>
 */
public interface CommentBroadcastPublisher {

    /**
     * 向指定帖子的评论频道广播一条评论变更消息。
     *
     * @param postCode 帖子对外编码
     * @param message  推送消息体
     */
    void broadcast(String postCode, CommentPushMessage message);
}