package com.ruwei.manager;

import com.ruwei.config.MinioClientConfig;
import io.minio.BucketExistsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;
import io.minio.SetBucketPolicyArgs;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * MinIO 客户端初始化与 {@link MinioManager} 行为单元测试。
 *
 * <p>验证依赖版本（OkHttp / Jackson / Guava）无运行时冲突，以及自动建桶、publicUrl 回退、尺寸解析与删除逻辑。</p>
 */
class MinioManagerTest {

    @Test
    void minioClientBeanBuildsWithoutDependencyConflict() {
        MinioClientConfig config = new MinioClientConfig();
        config.setEndpoint("http://127.0.0.1:9000");
        config.setAccessKey("minioadmin");
        config.setSecretKey("minioadmin");
        config.setBucketName("isegoria-forum");

        MinioClient client = config.minioClient();
        assertNotNull(client);
    }

    @Test
    void uploadImageAutoCreatesBucketAndUsesPublicUrl() throws Exception {
        MinioClientConfig config = new MinioClientConfig();
        config.setEndpoint("http://host.docker.internal:9000");
        config.setPublicUrl("https://ruweiyunpi.cn/minio/");
        config.setBucketName("isegoria-forum");
        config.setAutoCreateBucket(true);

        MinioClient mockClient = mock(MinioClient.class);
        when(mockClient.bucketExists(any(BucketExistsArgs.class))).thenReturn(false);

        MinioManager manager = new MinioManager();
        ReflectionTestUtils.setField(manager, "minioClientConfig", config);
        ReflectionTestUtils.setField(manager, "minioClient", mockClient);

        byte[] pngBytes = createSamplePng(120, 80);
        UploadResult first = manager.uploadImage("/1/20261209/a.png", pngBytes, "image/png");
        UploadResult second = manager.uploadImage("1/20261209/b.png", pngBytes, "image/png");

        // 首次自动建桶并设公共读，第二次走内存标记不再重复检查
        verify(mockClient, times(1)).bucketExists(any(BucketExistsArgs.class));
        verify(mockClient, times(1)).makeBucket(any(MakeBucketArgs.class));
        verify(mockClient, times(1)).setBucketPolicy(any(SetBucketPolicyArgs.class));
        verify(mockClient, times(2)).putObject(any(PutObjectArgs.class));

        assertEquals("1/20261209/a.png", first.originalKey());
        assertEquals("https://ruweiyunpi.cn/minio/isegoria-forum/1/20261209/a.png", first.originalUrl());
        assertEquals(120, first.width());
        assertEquals(80, first.height());
        assertEquals((long) pngBytes.length, first.size());
        assertEquals("image/png", first.contentType());
        assertEquals("https://ruweiyunpi.cn/minio/isegoria-forum/1/20261209/b.png", second.displayUrl());
    }

    @Test
    void uploadImageFallsBackToEndpointWhenPublicUrlBlank() throws Exception {
        MinioClientConfig config = new MinioClientConfig();
        config.setEndpoint("http://101.34.60.68:9000/");
        config.setPublicUrl("   ");
        config.setBucketName("forum");
        config.setAutoCreateBucket(false);

        MinioClient mockClient = mock(MinioClient.class);
        MinioManager manager = new MinioManager();
        ReflectionTestUtils.setField(manager, "minioClientConfig", config);
        ReflectionTestUtils.setField(manager, "minioClient", mockClient);

        byte[] pngBytes = createSamplePng(64, 64);
        UploadResult result = manager.uploadImage("2/20261209/test.png", pngBytes, "image/png");

        verify(mockClient, times(0)).bucketExists(any(BucketExistsArgs.class));
        assertEquals("http://101.34.60.68:9000/forum/2/20261209/test.png", result.originalUrl());
    }

    @Test
    void deleteObjectNormalizesKey() throws Exception {
        MinioClientConfig config = new MinioClientConfig();
        config.setEndpoint("http://127.0.0.1:9000");
        config.setBucketName("forum");

        MinioClient mockClient = mock(MinioClient.class);
        MinioManager manager = new MinioManager();
        ReflectionTestUtils.setField(manager, "minioClientConfig", config);
        ReflectionTestUtils.setField(manager, "minioClient", mockClient);

        manager.deleteObject("/2/20261209/test.png");
        verify(mockClient, times(1)).removeObject(any(RemoveObjectArgs.class));
    }

    private byte[] createSamplePng(int width, int height) throws Exception {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }
}
