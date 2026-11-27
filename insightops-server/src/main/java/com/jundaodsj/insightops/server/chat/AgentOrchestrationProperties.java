package com.jundaodsj.insightops.server.chat;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

@Component
@ConfigurationProperties(prefix = "insightops.agent.orchestration")
public class AgentOrchestrationProperties {

    private boolean enabled = true;
    private int maxNodes = 64;
    private int maxParallelism = 6;
    private long maxModelTokens = 600_000;
    private BigDecimal maxEstimatedCostCny = new BigDecimal("36.000000");
    private int planningOutputTokens = 8_192;
    private int answerOutputTokens = 32_768;
    private int maxObservationCharacters = 128_000;
    private int maxContextCharacters = 480_000;

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public int getMaxNodes() { return maxNodes; }
    public void setMaxNodes(int maxNodes) { this.maxNodes = maxNodes; }
    public int getMaxParallelism() { return maxParallelism; }
    public void setMaxParallelism(int maxParallelism) { this.maxParallelism = maxParallelism; }
    public long getMaxModelTokens() { return maxModelTokens; }
    public void setMaxModelTokens(long maxModelTokens) { this.maxModelTokens = maxModelTokens; }
    public BigDecimal getMaxEstimatedCostCny() { return maxEstimatedCostCny; }
    public void setMaxEstimatedCostCny(BigDecimal maxEstimatedCostCny) {
        this.maxEstimatedCostCny = maxEstimatedCostCny;
    }
    public int getPlanningOutputTokens() { return planningOutputTokens; }
    public void setPlanningOutputTokens(int value) { planningOutputTokens = value; }
    public int getAnswerOutputTokens() { return answerOutputTokens; }
    public void setAnswerOutputTokens(int value) { answerOutputTokens = value; }
    public int getMaxObservationCharacters() { return maxObservationCharacters; }
    public void setMaxObservationCharacters(int value) { maxObservationCharacters = value; }
    public int getMaxContextCharacters() { return maxContextCharacters; }
    public void setMaxContextCharacters(int value) { maxContextCharacters = value; }
}
