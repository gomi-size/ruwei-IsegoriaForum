package com.ruwei.manager;

/**
 * 统一的对象/图片上传结果（MinIO 实现）。
 *
 * <p>展示图（displayKey / displayUrl）优先为 webp 压缩图；GIF 动图或未启用本地 webp 编码时与原图一致。</p>
 */
public record UploadResult(String originalKey, String displayKey, String originalUrl,
                           String displayUrl, Integer width, Integer height,
                           Long size, String contentType) {
}
