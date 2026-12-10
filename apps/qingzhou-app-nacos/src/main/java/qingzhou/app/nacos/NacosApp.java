package qingzhou.app.nacos;

import qingzhou.api.AppContext;
import qingzhou.api.QingzhouApp;
import qingzhou.api.annotations.App;

@App(icon = "/logo.png", roles = "admin",
        labels = "分布式协调与注册配置中心",
        name = {"Nacos应用", "en:Nacos Application"},
        info = {"Nacos配置中心和服务注册发现管理应用", "en:Nacos configuration center and service discovery management application."})
public class NacosApp implements QingzhouApp {
    /**
     * 连接信息由探测到的安装目录推导，各模型按所属实例自行取用，
     * 启动期不留共享状态，同机多个 Nacos 各走各的实例。
     * 服务地址、版本、运行模式与鉴权状态统一在"Nacos 仪表盘"展示，启动期不打日志。
     */
    @Override
    public void start(AppContext appContext) {
    }
}
