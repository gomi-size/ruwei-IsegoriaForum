package com.ruwei.component.notification.listener;

import com.ruwei.component.notification.Publisher.CommentBroadcastPublisher;
import com.ruwei.component.notification.event.CommentBroadcastEvent;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * 评论区实时广播事件监听器。
 *
 * <p>在评论新增/删除事务提交后（{@code AFTER_COMMIT}）于 {@code eventTaskExecutor} 线程池异步推送，
 * 避免事务未提交前端就看到脏数据，也不阻塞主写接口响应。</p>
 */
@Slf4j
@Component
public class CommentBroadcastEventListener {

    @Resource
    private CommentBroadcastPublisher commentBroadcastPublisher;

    @Async("eventTaskExecutor")
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onCommentBroadcast(CommentBroadcastEvent event) {
        try {
            if (event == null || event.getPayload() == null) {
                return;
            }
            commentBroadcastPublisher.broadcast(event.getPostCode(), event.getPayload());
        } catch (Exception e) {
            log.error("评论区广播事件处理失败，postCode={}",
                    event == null ? null : event.getPostCode(), e);
        }
    }
}