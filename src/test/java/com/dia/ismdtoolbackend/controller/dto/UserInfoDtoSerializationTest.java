package com.dia.ismdtoolbackend.controller.dto;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class UserInfoDtoSerializationTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void adminFlag_serializesAsAdmin() throws Exception {
        UserInfoDto dto = new UserInfoDto("u1", "User One", List.of("ROLE_ADMIN"), true);

        JsonNode json = mapper.readTree(mapper.writeValueAsString(dto));

        assertThat(json.get("admin").asBoolean()).isTrue();
        assertThat(json.has("isAdmin")).isFalse();
    }
}
