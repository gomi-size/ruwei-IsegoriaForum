package com.ruwei.manager;

import cn.hutool.core.util.StrUtil;
import com.ruwei.config.MinioClientConfig;
import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.SetBucketPolicyArgs;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * 基于 MinIO 的对象存储管理器（{@link ObjectStorageManager} 唯一实现）。
 *
 * <p>职责：封装 MinIO 的上传、下载、删除、桶懒初始化与 URL 拼接；不查业务表、不做业务判断。</p>
 *
 * <h3>关键约定</h3>
 * <ul>
 *   <li><b>懒初始化存储桶</b>：不在 Bean 启动阶段强连 MinIO（避免本地无 MinIO 时阻塞启动）；
 *       首次写入时若开启 {@code minio.auto-create-bucket}，检查桶是否存在，不存在则自动建桶并配置公共读策略。</li>
 *   <li><b>展示图策略</b>：MinIO 无服务端图片处理能力，非 GIF 图片尝试通过 {@link ImageIO} 本地转 webp，
 *       若当前运行环境无 webp 编码插件则自动回退展示原图，保证上传链路稳定。</li>
 *   <li><b>URL 拼接</b>：优先使用 {@code minio.public-url} 作为前缀（兼容 Docker 内网写 + 域名/Nginx 外网读），
 *       未配置时回退 {@code minio.endpoint}。</li>
 * </ul>
 */
@Slf4j
@Component
public class MinioManager implements ObjectStorageManager {

    /** MinIO 匿名只读桶策略模板（仅开放 GetObject，禁止列桶与写入） */
    private static final String PUBLIC_READ_POLICY_TEMPLATE = """
            {
              "Version": "2012-10-17",
              "Statement": [
                {
                  "Effect": "Allow",
                  "Principal": {"AWS": ["*"]},
                  "Action": ["s3:GetObject"],
                  "Resource": ["arn:aws:s3:::%s/*"]
                }
              ]
            }
            """;

    @Resource
    private MinioClientConfig minioClientConfig;

    @Resource
    private MinioClient minioClient;

    /** 存储桶就绪标记：校验通过后跳过后续重复 bucketExists 网络往返 */
    private volatile boolean bucketReady = false;

    /**
     * 上传原始对象（不处理图片，按原样上传）。
     *
     * @param key  对象 key（文件夹 + 文件名）
     * @param file 本地文件
     * @return 上传结果（原图与展示图一致）
     */
    @Override
    public UploadResult putObject(String key, File file) throws Exception {
        ensureBucketReady();
        String normalizedKey = normalizeKey(key);
        try (InputStream in = new FileInputStream(file)) {
            minioClient.putObject(PutObjectArgs.builder()
                    .bucket(minioClientConfig.getBucketName())
                    .object(normalizedKey)
                    .stream(in, file.length(), -1)
                    .build());
        }
        return buildMinimalResult(normalizedKey, file.length());
    }

    /**
     * 下载对象内容流（调用方负责关闭返回流）。
     *
     * @param key 对象 key（文件夹 + 文件名）
     * @return 对象输入流
     */
    @Override
    public InputStream getObject(String key) throws Exception {
        String normalizedKey = normalizeKey(key);
        return minioClient.getObject(GetObjectArgs.builder()
                .bucket(minioClientConfig.getBucketName())
                .object(normalizedKey)
                .build());
    }

    /**
     * 上传图片：上传原始图并尝试生成 webp 展示图，返回完整上传结果。
     *
     * <p>GIF 动图不做 webp 转换以保留动画帧；若运行环境未提供 webp 编码器，
     * 则展示图自动回退为原图，不影响上传成功。</p>
     *
     * @param key         MinIO 对象 key（服务端生成，不允许使用前端文件名）
     * @param bytes       图片字节
     * @param contentType 图片 MIME 类型
     * @return 包含原图/展示图 URL 与宽高的上传结果
     */
    @Override
    public UploadResult uploadImage(String key, byte[] bytes, String contentType) throws Exception {
        ensureBucketReady();
        String normalizedKey = normalizeKey(key);

        // 1. 非 GIF 动图尝试本地转 webp
        String webpKey = null;
        byte[] webpBytes = null;
        if (!"image/gif".equalsIgnoreCase(contentType)) {
            webpKey = toWebpKey(normalizedKey);
            webpBytes = convertToWebp(bytes);
        }

        // 2. 上传原图；webp 转换成功则追加上传展示图
        putBytes(normalizedKey, bytes, contentType);
        if (webpBytes != null) {
            putBytes(webpKey, webpBytes, "image/webp");
        }

        // 3. 组装返回结果（含图片宽高）
        return buildUploadResult(normalizedKey, webpKey, bytes, webpBytes, contentType);
    }

    /**
     * 上传图片文件（附带 webp 展示图生成尝试）。
     *
     * @param key  对象 key
     * @param file 本地图片文件
     * @return 上传结果
     */
    @Override
    public UploadResult putPictureObject(String key, File file) throws Exception {
        ensureBucketReady();
        String normalizedKey = normalizeKey(key);
        byte[] bytes;
        try (InputStream in = new FileInputStream(file)) {
            bytes = in.readAllBytes();
        }
        String webpKey = toWebpKey(normalizedKey);
        byte[] webpBytes = convertToWebp(bytes);
        putBytes(normalizedKey, bytes, null);
        if (webpBytes != null) {
            putBytes(webpKey, webpBytes, "image/webp");
        }
        String displayKey = webpBytes != null ? webpKey : normalizedKey;
        return new UploadResult(normalizedKey, displayKey, buildUrl(normalizedKey), buildUrl(displayKey),
                null, null, (long) bytes.length, null);
    }

    /**
     * 删除指定对象。
     *
     * @param key 对象 key
     */
    @Override
    public void deleteObject(String key) throws Exception {
        String normalizedKey = normalizeKey(key);
        minioClient.removeObject(RemoveObjectArgs.builder()
                .bucket(minioClientConfig.getBucketName())
                .object(normalizedKey)
                .build());
    }

    /**
     * 确保存储桶就绪：首次写入时按配置检查桶是否存在，缺失则自动建桶并配置公共读策略。
     */
    private void ensureBucketReady() throws Exception {
        if (!minioClientConfig.isAutoCreateBucket() || bucketReady) {
            return;
        }
        synchronized (this) {
            if (bucketReady) {
                return;
            }
            String bucket = minioClientConfig.getBucketName();
            boolean exists = minioClient.bucketExists(BucketExistsArgs.builder()
                    .bucket(bucket)
                    .build());
            if (!exists) {
                minioClient.makeBucket(MakeBucketArgs.builder()
                        .bucket(bucket)
                        .build());
                String policy = PUBLIC_READ_POLICY_TEMPLATE.formatted(bucket);
                minioClient.setBucketPolicy(SetBucketPolicyArgs.builder()
                        .bucket(bucket)
                        .config(policy)
                        .build());
                log.info("MinIO 存储桶不存在，已自动创建并配置公共读策略：bucket={}", bucket);
            }
            bucketReady = true;
        }
    }

    private void putBytes(String key, byte[] bytes, String contentType) throws Exception {
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
            PutObjectArgs.Builder builder = PutObjectArgs.builder()
                    .bucket(minioClientConfig.getBucketName())
                    .object(key)
                    .stream(in, bytes.length, -1);
            if (StrUtil.isNotBlank(contentType)) {
                builder.contentType(contentType);
            }
            minioClient.putObject(builder.build());
        }
    }

    private UploadResult buildUploadResult(String key, String webpKey, byte[] bytes,
                                           byte[] webpBytes, String contentType) {
        boolean hasWebp = webpKey != null && webpBytes != null;
        String displayKey = hasWebp ? webpKey : key;
        String originalUrl = buildUrl(key);
        String displayUrl = buildUrl(displayKey);
        Integer width = null;
        Integer height = null;

        // 优先读 webp 展示图尺寸，读不到再读原图
        ImageSize size = hasWebp ? readImageSize(webpBytes) : null;
        if (size == null) {
            size = readImageSize(bytes);
        }
        if (size != null) {
            width = size.width;
            height = size.height;
        }

        return new UploadResult(key, displayKey, originalUrl, displayUrl, width, height,
                (long) bytes.length, contentType);
    }

    private UploadResult buildMinimalResult(String key, long size) {
        String url = buildUrl(key);
        return new UploadResult(key, key, url, url, null, null, size, null);
    }

    /**
     * 拼接对外可访问的对象 URL：优先取 {@code minio.public-url}，未配置时回退 {@code minio.endpoint}。
     */
    private String buildUrl(String key) {
        String rawBase = StrUtil.isNotBlank(minioClientConfig.getPublicUrl())
                ? minioClientConfig.getPublicUrl()
                : minioClientConfig.getEndpoint();
        String baseUrl = StrUtil.removeSuffix(rawBase, "/");
        String bucket = minioClientConfig.getBucketName();
        return baseUrl + "/" + bucket + "/" + normalizeKey(key);
    }

    private String normalizeKey(String key) {
        return StrUtil.removePrefix(key, "/");
    }

    private String toWebpKey(String key) {
        int dot = key.lastIndexOf('.');
        return dot < 0 ? key + ".webp" : key.substring(0, dot) + ".webp";
    }

    /**
     * 尝试本地把图片字节转换为 webp。
     * 当前 JDK 默认 ImageIO 未内置 webp 编码器时返回 null，调用方自动回退展示原图。
     */
    private byte[] convertToWebp(byte[] bytes) {
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            BufferedImage image = ImageIO.read(in);
            if (image == null) {
                return null;
            }
            if (!ImageIO.write(image, "webp", out)) {
                return null;
            }
            return out.toByteArray();
        } catch (IOException e) {
            log.warn("本地 webp 转换失败，回退为原图展示：{}", e.getMessage());
            return null;
        }
    }

    private ImageSize readImageSize(byte[] bytes) {
        try (ByteArrayInputStream in = new ByteArrayInputStream(bytes)) {
            BufferedImage image = ImageIO.read(in);
            return image == null ? null : new ImageSize(image.getWidth(), image.getHeight());
        } catch (IOException e) {
            log.warn("读取图片尺寸失败：{}", e.getMessage());
            return null;
        }
    }

    private record ImageSize(int width, int height) {
    }
}
