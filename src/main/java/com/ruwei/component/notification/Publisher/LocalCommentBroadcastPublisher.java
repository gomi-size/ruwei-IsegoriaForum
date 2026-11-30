package com.ruwei.component.notification.Publisher;

import cn.hutool.core.util.StrUtil;
import com.ruwei.domain.dto.CommentPushMessage;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Component;

/**
 * 本地实现：通过 WebSocket(STOMP) 向 {@code /topic/post/{postCode}/comments} 广播评论变更。
 */
@Slf4j
@Component
public class LocalCommentBroadcastPublisher implements CommentBroadcastPublisher {

    /** 帖子评论区订阅路径前缀与后缀 */
    public static final String TOPIC_PREFIX = "/topic/post/";
    public static final String TOPIC_SUFFIX = "/comments";

    @Resource
    private SimpMessagingTemplate messagingTemplate;

    @Override
    public void broadcast(String postCode, CommentPushMessage message) {
        if (StrUtil.isBlank(postCode) || message == null) {
            return;
        }
        String destination = TOPIC_PREFIX + postCode + TOPIC_SUFFIX;
        try {
            messagingTemplate.convertAndSend(destination, message);
        } catch (Exception e) {
            // 实时推送失败不影响 DB 落库真相，记录告警即可
            log.warn("评论区 WS 广播失败，destination={}, action={}",
                    destination, message.getAction(), e);
        }
    }
}