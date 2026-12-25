package qingzhou.app.driver;

import java.io.*;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import org.osgi.framework.*;
import org.osgi.service.cm.Configuration;
import org.osgi.service.cm.ConfigurationAdmin;
import qingzhou.api.*;
import qingzhou.api.action.Overview;
import qingzhou.common.FileUtil;
import qingzhou.crypto.Crypto;
import qingzhou.dto.meta.*;
import qingzhou.json.Json;
import qingzhou.logger.Logger;
import qingzhou.logger.LoggerProvider;

public class AppDriver implements BundleActivator {
    // 单应用图标上限取自注册协议常量（qingzhou.registry.Constants.MAX_ICON_BYTES），中心侧按同一值换算校验；
    // 超限只忽略图标并报错，不阻断应用启动。本类已导入 OSGi 的同名 Constants，故此处用全限定名
    private BundleContext context;
    private AppMeta appMeta;
    private AppContextImpl appContext;

    private final Set<ServiceReference<?>> serviceReferences = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> serviceObjects = new ConcurrentHashMap<>();

    @Override
    public void start(BundleContext context) throws Exception {
        this.context = context;

        appMeta = new AppMeta();
        appMeta.setApp(parseAnnotations());

        String location = context.getBundle().getLocation();
        int open = location.lastIndexOf('['), close = location.lastIndexOf(']');
        String seq = open > -1 && close > open ? location.substring(open + 1, close) : "";
        boolean multiInstance = !seq.trim().isEmpty();
        String instanceName = context.getBundle().getSymbolicName() + (multiInstance ? "[" + seq + "]" : "");

        appContext = new AppContextImpl(this, context, appMeta);
        Map<String, String> appConfig = parseAppConfig();
        appContext.appConfig = Collections.unmodifiableMap(appConfig);

        String code = appConfig.get("code");
        if (code != null && !code.trim().isEmpty()) appMeta.getApp().code = code.trim();
        if (multiInstance) appMeta.getApp().code += "[" + seq.trim() + "]";

        // 图标内容在此一次性读入元数据，/icon 请求只读取不再落盘
        appMeta.getApp().iconBase64 = loadIconBase64(appMeta.getApp().icon);

        // 是否启用探测取自应用清单，与引擎决定"走探测流程还是直接启动"用的是同一项（见 QingzhouMain.startBundles）
        appMeta.getApp().detectionEnabled = isDetectionEnabled(context);
        // 探测结果按符号名+序号分键，避免多 bundle 互相覆盖与清除竞态（见 InstanceReconciler）
        appContext.detectedPath = context.getProperty("Qingzhou-Detected-Path." + instanceName);
        // 随元数据上报，供中心区分同一应用的多实例（探测路径即实例身份）
        appMeta.getApp().detectedPath = appContext.detectedPath;
        // 只记键不缓存值：收敛器每拍刷新 PID，应用运行期按次读取才能拿到进程重启后的新值
        appContext.detectedPidKey = "Qingzhou-Detected-Pid." + instanceName;

        // 占位实例由收敛器在未探测到目标时启动：只注册元数据，不加载应用类、不执行应用与模型生命周期
        appContext.isPlaceholder = Boolean.parseBoolean(
                context.getProperty("Qingzhou-Detected-Placeholder." + instanceName));
        if (!appContext.isPlaceholder) {
            appContext.qingzhouApp = (QingzhouApp) Class.forName(appMeta.getApp().className).getDeclaredConstructor().newInstance();
            initAppModels();
            validateOverviewFields();
        }

        appContext.start();
    }

    @Override
    public void stop(BundleContext context) {
        appContext.stop();
        serviceReferences.forEach(context::ungetService);
        serviceReferences.clear();
        serviceObjects.clear(); // 缓存的服务包装实例随 bundle 停止失效，重复 start 须重新获取
    }

    // 与引擎共用的跨模块契约：清单项的键名与"未声明即未启用"的默认值见 qingzhou.engine.detection.DetectionAttributes
    private static boolean isDetectionEnabled(BundleContext context) {
        String value = context.getBundle().getHeaders().get("Qingzhou-Detection-Enabled");
        return value != null && Boolean.parseBoolean(value.trim());
    }

    <T> T getService(Class<T> serviceType, String name) {
        String cacheKey = serviceType.getName() + (name == null ? "" : "~" + name);
        Object cached = serviceObjects.get(cacheKey);
        if (cached != null) return serviceType.cast(cached);

        T service = loadService(serviceType, name);
        // 只缓存命中结果：目标服务可能晚于首次调用注册，缓存 null 会让其永远不可见
        if (service != null) serviceObjects.put(cacheKey, service);
        return service;
    }

    private <T> T loadService(Class<T> serviceType, String name) {
        if (serviceType == Logger.class) return serviceType.cast(loadAppLogger(name));

        ServiceReference<?> serviceReference = null;
        if (name != null) {
            try {
                // name 既可能是服务自身的 service.pid（如共享函数），也可能是工厂配置 qingzhou-jdbc~h2 中 ~ 之后的实例名（此时 SCR 注册的 service.pid 为 qingzhou-jdbc~h2）。
                // 其中 *~ 是有意的通配前缀，只转义 name 本身
                String escapedName = escapeFilterValue(name);
                Collection<ServiceReference<T>> serviceReferences = context.getServiceReferences(serviceType,
                        "(|(" + Constants.SERVICE_PID + "=" + escapedName + ")(" + Constants.SERVICE_PID + "=*~" + escapedName + "))");
                if (!serviceReferences.isEmpty()) serviceReference = serviceReferences.iterator().next();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        } else {
            serviceReference = context.getServiceReference(serviceType);
        }
        if (serviceReference == null) return null;

        serviceReferences.add(serviceReference);
        Object service = context.getService(serviceReference);
        // 服务已注册但对象不可得（如组件激活失败、服务被并发注销）：立即失败，
        // 避免把 null 包装成 Logger 交给应用，使其在调用处才以 NPE 暴露
        if (service == null) throw new IllegalStateException("service object unavailable: " + serviceType.getName()
                + (name == null ? "" : "~" + name));
        return serviceType.cast(service);
    }

    // 应用日志器是命名日志器：经 LoggerProvider 按名获取，不参与通用服务查找；
    // 未指定名称时取应用默认日志器，未配置该名称时由 LoggerProvider 回退默认日志器
    private Logger loadAppLogger(String name) {
        ServiceReference<LoggerProvider> reference = context.getServiceReference(LoggerProvider.class);
        serviceReferences.add(reference);
        LoggerProvider provider = context.getService(reference);
        // 应用默认日志器名称：qingzhou-logger.loggers 中约定的应用日志器，由本模块维护
        return new AppLogger(appMeta.getApp().code, provider.getLogger(name == null ? "app" : name));
    }

    // OSGi filter 为 LDAP 语法，值中的 \ * ( ) 必须转义：否则会破坏语法，
    // 或让 name 为 * 时匹配到任意服务，导致应用拿到错误的服务实例
    static String escapeFilterValue(String value) {
        StringBuilder escaped = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' || c == '*' || c == '(' || c == ')') escaped.append('\\');
            escaped.append(c);
        }
        return escaped.toString();
    }

    private App parseAnnotations() throws Exception {
        URL annotationFile = context.getBundle().getResource("/QZ-INF/annotation.json");
        if (annotationFile == null)
            throw new IllegalStateException("Missing /QZ-INF/annotation.json in bundle: " + context.getBundle().getSymbolicName());

        try (InputStream inputStream = annotationFile.openStream();
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            FileUtil.copyStream(inputStream, bos);
            return getService(Json.class, null).fromJson(new String(bos.toByteArray(), StandardCharsets.UTF_8), App.class);
        }
    }

    // 返回 null 表示无图标：图标名、路径缺失、资源不存在、读取失败或超出上限。
    // 须与 App.iconBase64 的默认值一致，改成空串会让无图标的应用也把该字段写进注册报文；
    // 图标只用于展示，任何失败都只记录并忽略，不阻断应用启动
    private String loadIconBase64(String icon) {
        if (icon == null || !icon.startsWith("/")) return null;

        try (InputStream resource = AppDriver.class.getResourceAsStream(icon)) {
            if (resource == null) return null;

            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            FileUtil.copyStream(resource, bos);
            byte[] bytes = bos.toByteArray();
            if (bytes.length > qingzhou.registry.Constants.MAX_ICON_BYTES) {
                logIconIssue("app icon ignored, exceeds " + qingzhou.registry.Constants.MAX_ICON_BYTES
                        + " bytes: app=" + appMeta.getApp().code + ", icon=" + icon + ", bytes=" + bytes.length, null);
                return null;
            }

            Crypto crypto = getService(Crypto.class, null);
            return crypto.getBase64Coder().encode(bytes);
        } catch (IOException e) {
            logIconIssue("failed to read app icon: app=" + appMeta.getApp().code + ", icon=" + icon, e);
            return null;
        }
    }

    // 图标只用于展示：日志能力缺失时放弃记录，不得反过来阻断应用启动
    private void logIconIssue(String message, Throwable error) {
        try {
            Logger logger = getService(Logger.class, null);
            if (error == null) logger.error(message);
            else logger.error(message, error);
        } catch (Exception ignored) {
            // 记录失败不影响主流程
        }
    }

    private Map<String, String> parseAppConfig() throws IOException {
        Map<String, String> appConfig = new HashMap<>();
        ServiceReference<ConfigurationAdmin> serviceReference = context.getServiceReference(ConfigurationAdmin.class);
        if (serviceReference == null) return appConfig; // ConfigurationAdmin 缺失时按无配置处理，避免 NPE

        try {
            ConfigurationAdmin configurationAdmin = context.getService(serviceReference);
            addAppConfig(configurationAdmin.getFactoryConfiguration("app",
                    context.getBundle().getSymbolicName(), null), appConfig);
        } finally {
            context.ungetService(serviceReference);
        }
        return appConfig;
    }

    private static void addAppConfig(Configuration appConfiguration, Map<String, String> appConfig) {
        Dictionary<String, Object> properties = appConfiguration.getProperties();
        if (properties == null) return;
        for (Enumeration<?> keys = properties.keys(); keys.hasMoreElements(); ) {
            String key = (String) keys.nextElement();
            if (key.equals(Constants.SERVICE_PID) || key.equals(ConfigurationAdmin.SERVICE_FACTORYPID)) continue;
            Object value = properties.get(key);
            if (value != null) {
                appConfig.put(key, String.valueOf(value)); // 配置值不保证是 String，且 Hashtable 不接受 null 值
            }
        }
    }

    private void initAppModels() {
        appMeta.getApp().models.forEach(model -> {
            try {
                ModelBase modelBase = (ModelBase) Class.forName(model.className).getDeclaredConstructor().newInstance();
                modelBase.setAppContext(appContext);
                appContext.modelInstances.put(model, modelBase);

                model.fields.forEach(modelField -> {
                    try {
                        // code 是请求参数与返回 Map 的键，可与 Java 字段名不同，取值只能按字段名反射
                        Object val = modelBase.getClass().getField(modelField.fieldName).get(modelBase);
                        if (val != null) modelField.default_value = val.toString();
                    } catch (Throwable e) {
                        String msg = "failed to parse default value, model: " + model.code
                                + ", field: " + modelField.fieldName + ", cause: " + e;
                        Logger logger = getService(Logger.class, null);
                        // Logger 服务未注册时降级 stderr，不掩盖原始解析异常
                        if (logger != null) logger.warn(msg);
                        else System.err.println(msg);
                    }
                });

                model.actions.forEach(action -> {
                    try {
                        appContext.actionMethods.put(resolveActionKey(model, action),
                                modelBase.getClass().getMethod(action.methodName, Request.class));
                    } catch (Throwable ignored) {
                        // 实现的 Show List 等类型的默认方法不只有 Request.class 一个参数
                        // 他们在 invokeAction 中被委派到 DefaultAction 中处理
                    }
                });
            } catch (Throwable e) {
                throw new RuntimeException(e);
            }
        });
    }

    static String resolveActionKey(Model model, ModelAction action) {
        return model.code + "->" + action.code;
    }

    // 概览标注只影响展示：标注错误只记录，不剔除也不阻断应用启动；
    // 错误标注不会出现在任何概览页上——兜底在中心侧 fail-closed 闸门：目标模型不存在或没有 overview 动作时请求一律被拒
    private void validateOverviewFields() {
        Set<String> overviewModels = new HashSet<>();
        appContext.modelInstances.forEach((model, instance) -> {
            if (instance instanceof Overview) overviewModels.add(model.code);
        });
        for (Model model : appMeta.getApp().models) {
            for (ModelField field : model.fields) {
                for (String code : field.overview) {
                    if (code == null || code.trim().isEmpty()) continue;
                    if (field.field_type != FieldType.monitor) {
                        logOverviewIssue("overview requires monitor field, field: " + model.code + "." + field.code);
                        break;
                    }
                    if (!overviewModels.contains(code)) {
                        // 区分两类错误：模型不存在多为拼写错误；模型存在但不是概览多为忘了实现 Overview 接口
                        boolean exists = appMeta.getApp().models.stream().anyMatch(m -> m.code.equals(code));
                        logOverviewIssue("overview references " + (exists ? "non-overview model: " : "unknown model: ")
                                + model.code + "." + field.code + " -> " + code);
                    }
                }
            }
        }
    }

    // 概览只用于展示：日志能力缺失时放弃记录，不得反过来阻断应用启动
    private void logOverviewIssue(String message) {
        try {
            Logger logger = getService(Logger.class, null);
            if (logger == null) {
                System.err.println(message);
                return;
            }
            logger.warn(message);
        } catch (Exception ignored) {
            // 记录失败不影响主流程
        }
    }
}
