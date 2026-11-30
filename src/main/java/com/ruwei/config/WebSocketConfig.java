package com.ruwei.config;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.StrUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ruwei.component.notification.Publisher.LocalCommentBroadcastPublisher;
import com.ruwei.domain.Enum.PostStatusEnum;
import com.ruwei.domain.Enum.PostVisibilityEnum;
import com.ruwei.domain.empty.Post;
import com.ruwei.manager.FollowCacheManager;
import com.ruwei.service.PostService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.converter.DefaultContentTypeResolver;
import org.springframework.messaging.converter.MappingJackson2MessageConverter;
import org.springframework.messaging.converter.MessageConverter;
import org.springframework.messaging.simp.config.ChannelRegistration;
import org.springframework.messaging.simp.config.MessageBrokerRegistry;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.ChannelInterceptor;
import org.springframework.messaging.support.MessageHeaderAccessor;
import org.springframework.util.MimeTypeUtils;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
import org.springframework.web.socket.config.annotation.StompEndpointRegistry;
import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.security.Principal;
import java.util.List;
import java.util.Map;

/**
 * WebSocket(STOMP) 全局配置。
 *
 * <p>同时承载两类实时推送：</p>
 * <ul>
 *   <li><b>个人私信通知</b>：{@code /user/{id}/queue/notify}（仅已登录用户可订阅）；</li>
 *   <li><b>帖子评论区广播</b>：{@code /topic/post/{postCode}/comments}（支持登录用户与游客订阅，
 *       订阅时按帖子状态与 {@code visibility} 做可见性鉴权，防越权监听私密/仅粉丝帖）。</li>
 * </ul>
 */
@Slf4j
@Configuration
@EnableWebSocketMessageBroker
public class WebSocketConfig implements WebSocketMessageBrokerConfigurer {

    /** 与登录逻辑/SaTokenConfigure 保持一致的 token cookie 名 */
    private static final String TOKEN_COOKIE = "isegoria";
    /** 握手阶段把内部 id 暂存到 session attributes 的 key */
    static final String LOGIN_ID_ATTR = "loginId";

    @Resource
    private ObjectMapper objectMapper;

    @Resource
    @Lazy // 避免配置类初始化阶段与业务 Service 产生循环依赖
    private PostService postService;

    @Resource
    @Lazy // 避免配置类初始化阶段过早拉起缓存管理 Bean
    private FollowCacheManager followCacheManager;

    @Override
    public void registerStompEndpoints(StompEndpointRegistry registry) {
        // 端点 /ws（context-path 下即 /api/ws）；withSockJS 兼容无原生 WS 的环境
        registry.addEndpoint("/ws")
                .setAllowedOriginPatterns("*")
                .addInterceptors(new AuthHandshakeInterceptor())
                .withSockJS();
    }

    @Override
    public void configureMessageBroker(MessageBrokerRegistry registry) {
        registry.enableSimpleBroker("/topic", "/queue");   // 服务端→客户端的广播/点对点前缀
        registry.setUserDestinationPrefix("/user");          // /user/{id}/queue/notify 用户私有目的地
        registry.setApplicationDestinationPrefixes("/app");   // 客户端→服务端发送前缀
    }

    @Override
    public void configureClientInboundChannel(ChannelRegistration registration) {
        registration.interceptors(new AuthChannelInterceptor(postService, followCacheManager));
    }

    /**
     * 复用容器中的 {@link ObjectMapper}（含 JsonConfig 的 Long→String 序列化规则），
     * 避免 STOMP 默认创建独立 ObjectMapper 导致雪花 ID 在前端精度丢失。
     */
    @Override
    public boolean configureMessageConverters(List<MessageConverter> messageConverters) {
        DefaultContentTypeResolver resolver = new DefaultContentTypeResolver();
        resolver.setDefaultMimeType(MimeTypeUtils.APPLICATION_JSON);
        MappingJackson2MessageConverter converter = new MappingJackson2MessageConverter();
        converter.setObjectMapper(objectMapper);
        converter.setContentTypeResolver(resolver);
        messageConverters.add(converter);
        return false; // 仅使用当前配置的 converter，不再追加默认的 Jackson converter
    }

    /**
     * ① 握手拦截器：HTTP 升级为 WS 时尝试解析 Sa-Token Cookie。
     *
     * <p>有合法 token 则把内部 id 写入 session attributes；无 token 或 token 失效时仍放行（作为游客连接），
     * 后续由 {@link AuthChannelInterceptor} 在 SUBSCRIBE 阶段按目的地精细鉴权。</p>
     */
    static class AuthHandshakeInterceptor implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                       WebSocketHandler wsHandler, Map<String, Object> attributes) {
            if (request instanceof ServletServerHttpRequest servletRequest) {
                var cookies = servletRequest.getServletRequest().getCookies();
                String token = null;
                if (cookies != null) {
                    for (var c : cookies) {
                        if (TOKEN_COOKIE.equals(c.getName())) {
                            token = c.getValue();
                            break;
                        }
                    }
                }
                if (StrUtil.isNotBlank(token)) {
                    try {
                        Object loginId = StpUtil.getLoginIdByToken(token);
                        if (loginId != null) {
                            attributes.put(LOGIN_ID_ATTR, Long.valueOf(loginId.toString()));
                        }
                    } catch (Exception e) {
                        // 令牌失效降级为游客会话，不阻断公开帖评论订阅
                        log.warn("WS handshake token invalid, fallback to guest session");
                    }
                }
            }
            return true;
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Exception ex) {
        }
    }

    /**
     * ② 入站拦截器：CONNECT 绑定 Principal；SUBSCRIBE 校验私有队列登录态与帖子评论频道可见性。
     *
     * <p>非法订阅通过返回 {@code null} 静默丢弃，而不是抛异常——避免 STOMP Broker 发 ERROR 帧
     * 把同一页面上其他合法订阅一并断开。</p>
     */
    static class AuthChannelInterceptor implements ChannelInterceptor {

        private final PostService postService;
        private final FollowCacheManager followCacheManager;

        AuthChannelInterceptor(PostService postService, FollowCacheManager followCacheManager) {
            this.postService = postService;
            this.followCacheManager = followCacheManager;
        }

        @Override
        public Message<?> preSend(Message<?> message, MessageChannel channel) {
            StompHeaderAccessor accessor =
                    MessageHeaderAccessor.getAccessor(message, StompHeaderAccessor.class);
            if (accessor == null || accessor.getCommand() == null) {
                return message;
            }

            StompCommand command = accessor.getCommand();
            if (StompCommand.CONNECT.equals(command)) {
                Map<String, Object> attrs = accessor.getSessionAttributes();
                Long loginId = attrs == null ? null : (Long) attrs.get(LOGIN_ID_ATTR);
                if (loginId != null) {
                    final long uid = loginId;
                    accessor.setUser(() -> String.valueOf(uid)); // Principal.getName() = 内部id
                }
                return message;
            }

            if (StompCommand.SUBSCRIBE.equals(command)) {
                String destination = accessor.getDestination();
                Long loginId = resolveLoginId(accessor);
                if (!canSubscribe(destination, loginId)) {
                    log.warn("WS 拒绝订阅：destination={}, loginId={}", destination, loginId);
                    return null;
                }
                return message;
            }

            if (StompCommand.SEND.equals(command)) {
                // 禁止未登录客户端通过 /app 发送消息
                if (resolveLoginId(accessor) == null) {
                    log.warn("WS 拒绝未登录 SEND：destination={}", accessor.getDestination());
                    return null;
                }
            }
            return message;
        }

        /** 解析当前会话的用户内部 id（未登录游客返回 null） */
        private Long resolveLoginId(StompHeaderAccessor accessor) {
            Principal user = accessor.getUser();
            if (user != null && StrUtil.isNotBlank(user.getName())) {
                try {
                    return Long.valueOf(user.getName());
                } catch (NumberFormatException ignored) {
                    // ignore
                }
            }
            Map<String, Object> attrs = accessor.getSessionAttributes();
            return attrs == null ? null : (Long) attrs.get(LOGIN_ID_ATTR);
        }

        /** 订阅目的地鉴权 */
        private boolean canSubscribe(String destination, Long loginId) {
            if (StrUtil.isBlank(destination)) {
                return false;
            }
            // 1. 用户私有通知队列：必须登录
            if (destination.startsWith("/user/") || destination.startsWith("/queue/")) {
                return loginId != null;
            }
            // 2. 帖子评论区频道：/topic/post/{postCode}/comments
            String prefix = LocalCommentBroadcastPublisher.TOPIC_PREFIX;
            String suffix = LocalCommentBroadcastPublisher.TOPIC_SUFFIX;
            if (destination.startsWith(prefix) && destination.endsWith(suffix)
                    && destination.length() > prefix.length() + suffix.length()) {
                String postCode = destination.substring(prefix.length(), destination.length() - suffix.length());
                if (StrUtil.isBlank(postCode) || postCode.contains("/")) {
                    return false;
                }
                return canWatchPostComments(postCode, loginId);
            }
            // 3. 其他未登记的 /topic 目的地默认拒绝
            return false;
        }

        /** 校验当前用户/游客是否有权订阅指定帖子的评论广播 */
        private boolean canWatchPostComments(String postCode, Long loginId) {
            Post post = postService.lambdaQuery()
                    .eq(Post::getPostCode, postCode)
                    .one();
            if (post == null || !PostStatusEnum.PUBLISHED.matches(post.getStatus())) {
                return false;
            }
            // 公开帖：登录用户与游客均放行
            if (PostVisibilityEnum.PUBLIC.matches(post.getVisibility())) {
                return true;
            }
            // 非公开帖：游客一律拒绝
            if (loginId == null) {
                return false;
            }
            // 帖主本人放行
            if (loginId.equals(post.getUserId())) {
                return true;
            }
            // 仅粉丝可见：校验是否关注了帖主
            if (PostVisibilityEnum.FANS_ONLY.matches(post.getVisibility())) {
                return Boolean.TRUE.equals(followCacheManager.isFollowing(loginId, post.getUserId()));
            }
            // 私密帖：仅帖主可见（上面已判断），其余拒绝
            return false;
        }
    }
}