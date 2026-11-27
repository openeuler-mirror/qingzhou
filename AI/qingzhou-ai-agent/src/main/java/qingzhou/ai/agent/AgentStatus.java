package qingzhou.ai.agent;

/**
 * 任务状态。RUNNING 之外的三个状态均为终态，不可再流转。
 */
public enum AgentStatus {
    RUNNING, SUCCEEDED, FAILED, CANCELLED
}
