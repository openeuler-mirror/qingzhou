package qingzhou.registry;

import java.util.function.BooleanSupplier;

import qingzhou.api.AppContext;
import qingzhou.dto.RequestImpl;

public interface AppStubLocal extends AppStub {
    AppContext getAppContext();

    default String monitorTarget(boolean refresh) {
        return null;
    }

    default void invokeApp(RequestImpl request, BooleanSupplier stillCurrent) throws Throwable {
        if (stillCurrent.getAsBoolean()) {
            invokeApp(request);
        } else {
            request.getResponse().setSuccess(true);
        }
    }
}
