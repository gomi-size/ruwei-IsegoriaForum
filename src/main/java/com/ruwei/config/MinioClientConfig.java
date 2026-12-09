package com.ruwei.config;

import io.minio.MinioClient;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MinIO 对象存储客户端配置。
 *
 * <p>读取 {@code application*.yml} 中的 {@code minio.*} 配置项并注册全局 {@link MinioClient} Bean，
 * 作为全站唯一对象存储后端（替代原腾讯云 COS）。</p>
 *
 * <h3>关键约定</h3>
 * <ul>
 *   <li><b>{@code endpoint} 必须指向 S3 API 端口</b>：默认 {@code 9000}（而非 Web Console 的 {@code 9001}），
 *       容器部署时可填宿主机/内网地址。</li>
 *   <li><b>{@code publicUrl} 区分内外网访问</b>：返回给前端的展示 URL 优先使用 {@code publicUrl}
 *       （如 HTTPS 域名反代路径 {@code https://ruweiyunpi.cn/minio}），未配置时自动回退到 {@code endpoint}。</li>
 *   <li><b>凭据外置</b>：生产与本地真实密钥通过环境变量或 gitignored 的 {@code application-local.yml} 注入。</li>
 * </ul>
 */
@Configuration
@ConfigurationProperties(prefix = "minio")
@Data
public class MinioClientConfig {

    /**
     * MinIO S3 API 服务地址（必须为 API 端口，例如 http://127.0.0.1:9000）
     */
    private String endpoint;

    /**
     * 对外访问域名/路径前缀（可选，例如 https://ruweiyunpi.cn/minio 或 http://公网IP:9000）。
     * 为空时返回的图片 URL 自动回退使用 {@link #endpoint}。
     */
    private String publicUrl;

    /**
     * 访问账号（Access Key / Root User）
     */
    private String accessKey;

    /**
     * 访问密钥（Secret Key / Root Password，注意不要泄露）
     */
    private String secretKey;

    /**
     * 存储桶名称
     */
    private String bucketName;

    /**
     * 首次上传时若存储桶不存在，是否自动创建并设置匿名只读策略（默认 true）
     */
    private boolean autoCreateBucket = true;

    /**
     * 构建并注册 {@link MinioClient} 单例。
     *
     * @return MinIO 官方客户端实例
     */
    @Bean
    public MinioClient minioClient() {
        return MinioClient.builder()
                .endpoint(endpoint)
                .credentials(accessKey, secretKey)
                .build();
    }
}
