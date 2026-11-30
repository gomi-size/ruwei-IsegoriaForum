package com.ruwei.es.service;

import cn.dev33.satoken.stp.StpUtil;
import cn.hutool.core.util.StrUtil;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ruwei.component.assembler.BoardBriefFiller;
import com.ruwei.component.assembler.TagBriefFiller;
import com.ruwei.domain.vo.PostBrowseVO;
import com.ruwei.es.doc.PostDoc;
import com.ruwei.service.LikeService;
import com.ruwei.service.PostService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.core.SearchHit;
import org.springframework.data.elasticsearch.core.SearchHits;
import org.springframework.data.elasticsearch.core.query.HighlightQuery;
import org.springframework.data.elasticsearch.core.query.highlight.Highlight;
import org.springframework.data.elasticsearch.core.query.highlight.HighlightField;
import org.springframework.data.elasticsearch.core.query.highlight.HighlightParameters;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import jakarta.annotation.Resource;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Slf4j
@Service
public class EsSearchService {

    @Resource
    private ElasticsearchOperations operations;
    @Resource
    private LikeService likeService;
    @Resource
    private BoardBriefFiller boardBriefFiller;

    /** 搜索降级兜底（ES 不可用时走 DB LIKE 查询，过滤口径与 ES 索引侧一致） */
    @Resource
    private PostService postService;

    /** ES 健康标记：true=正常走 ES；false=熔断中（窗口内搜索请求直接降级 DB） */
    private final AtomicBoolean esHealthy = new AtomicBoolean(true);

    /** 最近一次 ES 失败时间戳(ms)：熔断后用于判断半开试探窗口是否到期 */
    private final AtomicLong lastEsFailureMs = new AtomicLong(0L);

    /**
     * 熔断窗口时长(ms)：ES 异常后该窗口内不再尝试 ES、搜索直接降级 DB
     * （避免每次请求苦等连接超时）；窗口到期放行半开试探，成功即恢复。
     * 默认 30s，可用 {@code es.search.probe-window-ms} 覆盖。
     */
    @Value("${es.search.probe-window-ms:30000}")
    private long probeWindowMs;

    /** 话题标签批量装配（PostBrowseVO.tags，post_tag + tag 两表各查一次，防 N+1） */
    @Resource
    private TagBriefFiller tagBriefFiller;

    /**
     * 帖子搜索。
     *
     * <p>匹配逻辑（keyword 非空时三条件取 OR，至少命中其一）：</p>
     * <ol>
     *   <li><b>整词匹配</b>：multiMatch 多字段 title / plainText / tagNames / <b>nickname</b>
     *       （搜用户昵称可命中其公开帖子，如系统默认昵称 {@code ISEGORIA_xxxxxx}）；</li>
     *   <li><b>标题子串模糊</b>：wildcard 对 title 字段做 {@code *keyword*} 任意位置通配，
     *       等效 SQL LIKE %kw%，解决单字/词片段（如「越」→「越狱」）搜不到的问题；</li>
     *   <li><b>昵称子串模糊</b>：wildcard 对 nickname 字段做 {@code *keyword*} 任意位置通配
     *       （IK 分词产出小写 token，查询串统一小写 + 转义通配符），
     *       支持输入半截昵称（如 {@code GhTq}）也能命中。</li>
     * </ol>
     *
     * @param keyword 关键词（可为空，空则按条件浏览）
     * @param boardId 板块过滤（可空）
     * @param type    内容形态过滤（可空）
     * @param sort    排序：score(热度) / time(最新) / 默认相关度
     *
     * <p><b>容灾降级</b>：ES 异常时自动熔断并降级 {@link PostService#fallbackSearch}
     * （DB LIKE 兜底，过滤口径与索引侧一致）；熔断窗口（默认 30s，可用
     * {@code es.search.probe-window-ms} 配置）内搜索请求直接走 DB，窗口到期半开试探、
     * 成功即恢复。搜索接口不再因 ES 单点故障返回 500 / 等待连接超时。</p>
     */
    public Page<PostBrowseVO> searchPost(String keyword, Long boardId, Integer type,
                                         String sort, long current, long pageSize) {
        // 熔断窗口内：不再尝试 ES（避免每次请求苦等连接超时），直接走 DB 降级
        if (!allowEsAttempt()) {
            log.debug("ES 熔断中，搜索直接降级 DB：keyword={} boardId={} type={}", keyword, boardId, type);
            return postService.fallbackSearch(keyword, boardId, type, sort, current, pageSize);
        }

        NativeQuery query = NativeQuery.builder()
                .withQuery(q -> q.bool(b -> {
                    b.filter(f -> f.term(t -> t.field("visibility").value(1))); // 只搜公开
                    if (boardId != null) {
                        b.filter(f -> f.term(t -> t.field("boardId").value(boardId)));
                    }
                    if (type != null) {
                        b.filter(f -> f.term(t -> t.field("type").value(type)));
                    }
                    if (StrUtil.isNotBlank(keyword)) {
                        // 转义 wildcard 特殊字符（\ * ?），小写化对齐 IK 英文 token
                        String escaped = keyword.toLowerCase(Locale.ROOT)
                                .replace("\\", "\\\\")
                                .replace("*", "\\*")
                                .replace("?", "\\?");
                        b.must(m -> m.bool(mb -> mb
                                .should(sh -> sh.multiMatch(mm -> mm
                                        .fields("title", "plainText", "tagNames", "nickname")
                                        .query(keyword)))
                                // 标题子串模糊：等效 LIKE %kw%，解决单字/词片段搜不到（如「越」→「越狱」）
                                .should(sh -> sh.wildcard(w -> w.field("title").value("*" + escaped + "*")))
                                // 昵称子串模糊：支持输入半截昵称
                                .should(sh -> sh.wildcard(w -> w.field("nickname").value("*" + escaped + "*")))
                                .minimumShouldMatch("1")));
                    }
                    return b;
                }))
                .withPageable(PageRequest.of((int) (current - 1), (int) pageSize, buildSort(sort)))
                .withHighlightQuery(buildHighlight())
                .build();

        /*long start = System.currentTimeMillis();*/
        SearchHits<PostDoc> hits;
        try {
            hits = operations.search(query, PostDoc.class);
            // 正常 / 半开试探成功：若处于熔断态则恢复
            markEsRecovered();
        } catch (Exception e) {
            // ES 不可用：标记熔断 + 本次直接 DB 降级返回，接口不再 500
            markEsDown(e);
            return postService.fallbackSearch(keyword, boardId, type, sort, current, pageSize);
        }
/*
        log.info("ES 搜索 keyword={} boardId={} type={} sort={} 命中 {} 条，耗时 {}ms",
                keyword, boardId, type, sort, hits.getTotalHits(), System.currentTimeMillis() - start);
*/

        List<PostBrowseVO> list = new ArrayList<>();
        for (SearchHit<PostDoc> hit : hits) {
            PostBrowseVO vo = toBrowseVO(hit.getContent());
            // 高亮片段覆盖 title（含 <em>）
            List<String> titleHL = hit.getHighlightField("title");
            if (titleHL != null && !titleHL.isEmpty()) {
                vo.setTitle(titleHL.get(0));
            }
            // 高亮片段覆盖预览正文（命中上下文片段，天然即摘要，且保留 <em> 命中标记）
            List<String> plainHL = hit.getHighlightField("plainText");
            if (plainHL != null && !plainHL.isEmpty()) {
                vo.setContentPreview(plainHL.get(0));
            }
            list.add(vo);
        }

        Page<PostBrowseVO> page = new Page<>(current, pageSize);
        page.setRecords(list);
        page.setTotal(hits.getTotalHits());

        // 批量填充板块对象（DB 实时补查一次，防 N+1；无板块帖自动跳过）
        boardBriefFiller.fillBoardBrief(list);
        // 批量填充话题标签（post_tag + tag 两表各查一次，防 N+1）
        tagBriefFiller.fillTags(list);

        // 当前登录用户批量装配 isLiked（游客跳过；Redis pipeline 一次往返，缺失回源 DB，防 N+1）
        fillIsLiked(list);

        return page;
    }

    /**
     * 按当前登录用户批量填充 {@code isLiked}（对齐 11-like-module.md §13 末段设计）。
     *
     * <p>isLiked 是用户维度动态状态，不冗余进 ES 索引（会串号），查询后按本页 postIds
     * 一次 {@link LikeService#batchPostLiked} 装配；未登录（游客可访问 /search/post）
     * 直接跳过，VO.isLiked 保持 null，前端按未赞渲染。</p>
     *
     * @param list 本页已组装的 PostBrowseVO 列表（原地填充，不新建）
     */
    private void fillIsLiked(List<PostBrowseVO> list) {
        if (list == null || list.isEmpty() || !StpUtil.isLogin()) {
            return;
        }
        long loginId = StpUtil.getLoginIdAsLong();
        List<Long> postIds = list.stream()
                .map(PostBrowseVO::getId)
                .filter(Objects::nonNull)
                .toList();
        if (postIds.isEmpty()) {
            return;
        }
        // batchPostLiked 内部已处理 Redis 不可用 → 降级 DB，列表接口不会因 Redis 挂而报错
        Map<Long, Boolean> likedMap = likeService.batchPostLiked(postIds, loginId);
        list.forEach(vo -> {
            if (vo.getId() != null) {
                vo.setIsLiked(likedMap.getOrDefault(vo.getId(), false));
            }
        });
    }

    /**
     * 是否允许本次请求尝试访问 ES（熔断器判定）。
     *
     * <p>正常态恒放行；熔断态下，距最近一次失败已超过 {@link #probeWindowMs}
     * 才放行（半开试探：验证 ES 是否恢复，成功走 {@link #markEsRecovered()} 恢复、
     * 失败由 {@link #markEsDown(Exception)} 重新计时），否则直接降级 DB。</p>
     *
     * @return true=允许尝试 ES；false=熔断窗口内，调用方应直接降级
     */
    private boolean allowEsAttempt() {
        if (esHealthy.get()) {
            return true;
        }
        return System.currentTimeMillis() - lastEsFailureMs.get() >= probeWindowMs;
    }

    /**
     * 标记 ES 失败：进入/维持熔断态并重置失败时间戳（窗口从最后一次失败重新计时）。
     * 首次进入熔断打 ERROR 日志；熔断窗口内的降级请求由调用方打 debug，避免刷屏。
     *
     * @param e 触发熔断的 ES 异常
     */
    private void markEsDown(Exception e) {
        boolean firstFailure = esHealthy.compareAndSet(true, false);
        lastEsFailureMs.set(System.currentTimeMillis());
        if (firstFailure) {
            log.error("ES 检索异常，触发熔断：{}ms 内搜索请求将直接降级 DB。原因: {}",
                    probeWindowMs, e.toString());
        }
    }

    /**
     * 标记 ES 已恢复：熔断态 → 正常态（半开试探成功后调用；正常态下零操作）。
     * 恢复切换打 INFO 日志，便于观测熔断自愈。
     */
    private void markEsRecovered() {
        if (esHealthy.compareAndSet(false, true)) {
            log.info("ES 已恢复，搜索自动切回 ES 检索");
        }
    }

    private Sort buildSort(String sort) {
        if ("score".equals(sort)) {
            return Sort.by(Sort.Order.desc("score"), Sort.Order.desc("createdAt"));
        }
        if ("time".equals(sort)) {
            return Sort.by(Sort.Order.desc("createdAt"));
        }
        // 默认相关度（_score），ES 默认行为，不传 Sort
        return Sort.unsorted();
    }

    private HighlightQuery buildHighlight() {
        Highlight highlight = new Highlight(HighlightParameters.builder()
                .withPreTags(new String[]{"<em>"})
                .withPostTags(new String[]{"</em>"})
                .build(),
                List.of(new HighlightField("title"),
                        new HighlightField("plainText")));
        return new HighlightQuery(highlight, PostDoc.class);
    }

    private PostBrowseVO toBrowseVO(PostDoc d) {
        PostBrowseVO vo = new PostBrowseVO();
        vo.setId(d.getId());
        vo.setPostCode(d.getPostCode());
        vo.setUserId(d.getUserId());
        vo.setUserNickname(d.getNickname());
        vo.setUserAvatar(d.getAvatar());
        vo.setBoardId(d.getBoardId());
        vo.setTitle(d.getTitle());
        vo.setCover(d.getCover());
        // 默认预览正文：ES 纯文本字段截断（命中关键词时上方用高亮片段覆盖）
        vo.setContentPreview(StrUtil.maxLength(d.getPlainText(), 100));
        vo.setType(d.getType());
        vo.setLikeCount(d.getLikeCount());
        vo.setCommentCount(d.getCommentCount());
        vo.setCollectCount(d.getCollectCount());
        vo.setViewCount(d.getViewCount());
        vo.setIsTop(d.getIsTop());
        vo.setIsEssence(d.getIsEssence());
        vo.setCreatedAt(d.getCreatedAt());
        return vo;
    }
}
