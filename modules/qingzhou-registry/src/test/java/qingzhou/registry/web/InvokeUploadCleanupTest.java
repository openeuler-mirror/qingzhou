package qingzhou.registry.web;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;

import org.testng.Assert;
import org.testng.annotations.*;
import qingzhou.api.InputType;
import qingzhou.dto.RequestImpl;
import qingzhou.dto.meta.App;
import qingzhou.dto.meta.AppMeta;
import qingzhou.dto.meta.Model;
import qingzhou.dto.meta.ModelField;
import qingzhou.http.server.HttpHandler;
import qingzhou.http.server.HttpRequest;
import qingzhou.http.server.HttpResponse;
import qingzhou.json.Json;
import qingzhou.json.impl.JsonImpl;
import qingzhou.logger.Logger;
import qingzhou.logger.audit.AuditLogger;
import qingzhou.registry.AppStub;
import qingzhou.registry.PermissionChecker;
import qingzhou.registry.Registry;

/**
 * 流式上传收尾清理：qingzhou.instance 允许以相对路径传入（QingzhouMain 直接读取启动参数，不做规范化），
 * 此时上传临时文件的父目录是绝对路径，清理判定不得因路径形态不同而失效，否则临时文件只能等 24h TTL 兜底。
 * 走 HttpHandler 公开入口，multipart 报文按 RFC 2046 真实构造。
 */
public class InvokeUploadCleanupTest {
    private static final String BOUNDARY = "QzUploadBoundary";
    private static final String PATH = "/registry/invoke/inst1/app1/model1/add";
    private static final String FILE_CONTENT = "upload-content";

    private Path workDir;
    private String relativeInstance;
    private Invoke invoke;
    private CapturedResponse response;

    @BeforeMethod
    public void setUp() throws Exception {
        workDir = Files.createTempDirectory("qingzhou-upload-cleanup-test");
        // 相对实例路径以进程工作目录为基准（File 与 NIO 一致）：从当前目录相对化出指向 workDir 的路径，
        // 不改 user.dir——JDK 的 File 绝对化仍按启动目录解析，改属性会造成两套基准分裂
        relativeInstance = Paths.get("").toAbsolutePath().relativize(workDir).resolve("instance").toString();

        invoke = new Invoke();
        setField(invoke, "registry", registryStub());
        setField(invoke, "json", newJson());
        setField(invoke, "logger", proxyStub(Logger.class));
        setField(invoke, "permissionChecker", allowAllPermissions());
        setField(invoke, "auditLogger", proxyStub(AuditLogger.class));
        invoke.init(Collections.singletonMap("qingzhou.instance", relativeInstance));

        response = new CapturedResponse();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() {
        if (workDir != null) deleteRecursively(workDir.toFile());
    }

    @Test
    public void multipartUpload_relativeInstance_tempFilesRemovedOnComplete() throws Throwable {
        File uploadBase = workDir.resolve("instance").resolve("temp").resolve(Invoke.UPLOAD_TEMP_NAME).toFile();

        HttpHandler.StreamHandler stream = invoke.multipartStreamHandler();
        stream.onBegin(request(), response);
        stream.onNext(multipartBody());
        stream.onComplete();

        Assert.assertNotNull(response.body, "上传请求应正常完成并返回响应体");
        Assert.assertEquals(response.status, 200, "清理断言只在成功链路下有意义，失败链路不应进入本用例");
        Assert.assertTrue(uploadBase.isDirectory(), "上传基目录应已创建");
        File[] leftovers = uploadBase.listFiles();
        Assert.assertNotNull(leftovers);
        // 缺陷表现：close() 以 File.equals 比较相对 uploadBase 与绝对父目录，恒不相等，临时文件静默残留
        Assert.assertEquals(leftovers.length, 0,
                "请求收尾后上传临时目录应清空，实际残留: " + Arrays.toString(leftovers));
    }

    private static byte[] multipartBody() {
        // 必须两个文件分片：close() 先按相对形态的 currentTempFile 删掉最后一个，
        // 其余文件只能靠 uploadFileMap 记录的绝对路径清理——缺陷恰好残留非末尾的文件
        String body = "--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=\"payload\"; filename=\"first.bin\"\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "\r\n"
                + FILE_CONTENT + "\r\n"
                + "--" + BOUNDARY + "\r\n"
                + "Content-Disposition: form-data; name=\"payload\"; filename=\"last.bin\"\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "\r\n"
                + FILE_CONTENT + "\r\n"
                + "--" + BOUNDARY + "--\r\n";
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static HttpRequest request() {
        return (HttpRequest) Proxy.newProxyInstance(InvokeUploadCleanupTest.class.getClassLoader(),
                new Class<?>[]{HttpRequest.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPath": return PATH;
                        case "getMethod": return "POST";
                        case "getContentType": return "multipart/form-data; boundary=" + BOUNDARY;
                        case "getParameters": return Collections.emptyMap();
                        case "getRoles": return new String[]{"admin"};
                        case "getPrincipal": return "tester";
                        case "getRemoteHost": return "127.0.0.1";
                        default: return method.getReturnType() == boolean.class ? Boolean.FALSE : null;
                    }
                });
    }

    private static Registry registryStub() {
        App app = new App();
        app.roles = "*";
        Model model = new Model();
        model.code = "model1";
        ModelField field = new ModelField();
        field.code = "payload";
        field.input_type = InputType.file;
        model.fields.add(field);
        app.models.add(model);
        AppMeta meta = new AppMeta();
        meta.setApp(app);

        AppStub appStub = (AppStub) Proxy.newProxyInstance(InvokeUploadCleanupTest.class.getClassLoader(),
                new Class<?>[]{AppStub.class}, (proxy, method, args) -> {
                    if ("getAppMeta".equals(method.getName())) return meta;
                    if ("invokeApp".equals(method.getName())) {
                        // 业务侧只确认收到文件路径；临时文件删除由中心收尾负责
                        ((RequestImpl) args[0]).getResponse().data("ok");
                        return null;
                    }
                    return null;
                });
        return (Registry) Proxy.newProxyInstance(InvokeUploadCleanupTest.class.getClassLoader(),
                new Class<?>[]{Registry.class}, (proxy, method, args) ->
                        "getAppStub".equals(method.getName()) ? appStub : null);
    }

    private static PermissionChecker allowAllPermissions() {
        return (PermissionChecker) Proxy.newProxyInstance(InvokeUploadCleanupTest.class.getClassLoader(),
                new Class<?>[]{PermissionChecker.class}, (proxy, method, args) ->
                        method.getReturnType() == boolean.class ? Boolean.TRUE : null);
    }

    private static <T> T proxyStub(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(InvokeUploadCleanupTest.class.getClassLoader(),
                new Class<?>[]{type}, (proxy, method, args) ->
                        method.getReturnType() == boolean.class ? Boolean.FALSE : null));
    }

    private static Json newJson() {
        JsonImpl json = new JsonImpl();
        json.init();
        return json;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    private static final class CapturedResponse implements HttpResponse {
        private byte[] body;
        private int status = 200; // HTTP 未显式设置状态码时的默认值

        @Override
        public HttpResponse status(int status) {
            this.status = status;
            return this;
        }

        @Override
        public HttpResponse header(String name, String value) {
            return this;
        }

        @Override
        public HttpResponse addHeader(String name, String value) {
            return this;
        }

        @Override
        public HttpResponse contentType(String value) {
            return this;
        }

        @Override
        public HttpResponse contentTypeJsonUtf8() {
            return this;
        }

        @Override
        public HttpResponse send(String bodyAsUtf8) {
            return send(bodyAsUtf8.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public HttpResponse send(byte[] body) {
            this.body = body;
            return this;
        }

        @Override
        public HttpResponse async() {
            return this;
        }

        @Override
        public void finish() {
        }

        @Override
        public void redirect(String url) {
        }
    }
}