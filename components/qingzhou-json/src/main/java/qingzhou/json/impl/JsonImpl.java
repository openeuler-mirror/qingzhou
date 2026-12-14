package qingzhou.json.impl;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.*;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.module.SimpleAbstractTypeResolver;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.BeanSerializer;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import qingzhou.json.Json;

@Component
public class JsonImpl implements Json {
    private ObjectMapper objectMapper;
    private ObjectWriter prettyWriter;

    @Activate
    public void init() {
        objectMapper = new ObjectMapper();
        objectMapper.configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);
        objectMapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        // 输入边界：拒绝尾随 JSON 值与重复键，避免 {...}{...} 被静默截断造成解析歧义
        objectMapper.configure(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, true);
        objectMapper.configure(JsonParser.Feature.STRICT_DUPLICATE_DETECTION, true);
        // transient 表示本进程内部状态（如 registry 写入的存活时间/密钥版本），不随报文收发
        objectMapper.configure(MapperFeature.PROPAGATE_TRANSIENT_MARKER, true);
        // 元数据集合声明为 Set 接口时 Jackson 默认实例化 HashSet，迭代顺序改由 code 哈希决定，
        // 会把 annotation.json 里的字段声明顺序打乱（前端按该顺序渲染表单）。
        SimpleAbstractTypeResolver types = new SimpleAbstractTypeResolver();
        types.addMapping(Set.class, LinkedHashSet.class);
        SimpleModule module = new SimpleModule();
        module.setAbstractTypes(types);
        objectMapper.registerModule(module);
        prettyWriter = objectMapper.writerWithDefaultPrettyPrinter();
    }

    @Override
    public String toJson(Object src) throws Exception {
        return objectMapper.writeValueAsString(src);
    }

    @Override
    public String toJsonPretty(Object src) throws Exception {
        return prettyWriter.writeValueAsString(src);
    }

    @Override
    public String toJsonNonDefault(Object src) throws Exception {
        return objectMapper.writeValueAsString(toNonDefaultValue(src));
    }

    private Object toNonDefaultValue(Object value) throws Exception {
        if (value instanceof Collection) { // 集合按声明顺序展开
            Collection<?> collection = (Collection<?>) value;
            List<Object> items = new ArrayList<>(collection.size());
            for (Object item : collection) {
                items.add(toNonDefaultValue(item));
            }
            return items;
        }
        // 只有按属性包序列化的类型才展开：标量、枚举、时间与值类型、数组、Map 一律原样输出
        return isBean(value) ? toNonDefaultMap(value) : value;
    }

    private Map<String, Object> toNonDefaultMap(Object bean) throws Exception {
        Class<?> beanType = bean.getClass();
        Object defaults = beanType.getDeclaredConstructor().newInstance();

        Map<String, Object> nonDefault = new LinkedHashMap<>();
        for (Class<?> type = beanType; type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                // transient 是本进程内部状态，不随报文收发；子类同名字段已在前一轮处理
                if (Modifier.isStatic(modifiers) || Modifier.isTransient(modifiers)
                        || nonDefault.containsKey(field.getName())) {
                    continue;
                }
                field.setAccessible(true);
                Object value = field.get(bean);
                if (Objects.deepEquals(value, field.get(defaults))) continue;
                nonDefault.put(field.getName(), toNonDefaultValue(value));
            }
        }
        return nonDefault;
    }

    // 以 Jackson 实际选用的序列化器为准判定属性包类型，避免逐类型枚举叶子
    private boolean isBean(Object value) throws Exception {
        return value != null && objectMapper.getSerializerProviderInstance()
                .findValueSerializer(value.getClass(), null) instanceof BeanSerializer;
    }

    @Override
    public <T> T fromJson(String json, Class<T> classOfT) throws Exception {
        return objectMapper.readValue(json, classOfT);
    }
}
