package com.jundaodsj.insightops.server.localexecution;

import com.jundaodsj.insightops.identity.application.AccountWorkspaceStore.AccountRecord;
import com.jundaodsj.insightops.server.auth.CurrentAccount;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class LocalExecutionControllerTest {
    @Test
    void requiresTheSystemAdminToChangeAnOriginalDirectory() throws Exception {
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("localEngineeringRuns", mock(LocalEngineeringRuns.class));
        var controller = new LocalExecutionController(beans.getBeanProvider(LocalEngineeringRuns.class));
        var owner = new AccountRecord(UUID.randomUUID(), "engineer", "", UUID.randomUUID(),
                "Test workspace", "USER", "OWNER", "", false);
        MockMvcBuilders.standaloneSetup(controller).build().perform(put(
                        "/api/v1/reports/{reportId}/tasks/versions/{taskVersionId}/local-execution/runs/{runId}/worktree-target",
                        UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
                .requestAttr(CurrentAccount.ATTRIBUTE, owner)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"directory\":\"D:/project\"}"))
                .andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "登记仓库提交已变化，请刷新后重新选择起点。",
            "已有一项本地工程任务在执行，请查看进度后重试。"
    })
    void keepsActionableConflictDetailInTheHttpResponse(String reason) throws Exception {
        var service = mock(LocalEngineeringRuns.class);
        when(service.start(any(), any(), any(), any()))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, reason));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("localEngineeringRuns", service);
        var controller = new LocalExecutionController(beans.getBeanProvider(LocalEngineeringRuns.class));
        var operator = new AccountRecord(UUID.randomUUID(), "engineer", "", UUID.randomUUID(),
                "Test workspace", "USER", "OWNER", "", false);
        MockMvcBuilders.standaloneSetup(controller).build().perform(post(
                        "/api/v1/reports/{reportId}/tasks/versions/{taskVersionId}/local-execution/runs",
                        UUID.randomUUID(), UUID.randomUUID())
                .requestAttr(CurrentAccount.ATTRIBUTE, operator)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"requestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value(reason));
    }
}
