package com.mahindra.iot;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.web.servlet.MockMvc;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Boots the whole application context with every AWS client replaced by a mock, so wiring
 * regressions (missing beans, bad property placeholders, circular dependencies) fail the build
 * instead of the first deploy.
 */
@SpringBootTest(properties = {
        "athena.enabled=false",
        "simulator.enabled=false",
        "ai.analysis.enabled=false"
})
@AutoConfigureMockMvc
class ApplicationContextSmokeTest {

    @MockBean DynamoDbClient dynamoDbClient;
    @MockBean SnsClient snsClient;
    @MockBean SqsClient sqsClient;
    @MockBean AthenaClient athenaClient;
    @MockBean S3Client s3Client;

    @Autowired MockMvc mvc;

    @Test
    void contextStartsAndApiRequiresAuthentication() throws Exception {
        mvc.perform(get("/api/v1/health")).andExpect(status().isOk());
        mvc.perform(get("/api/v1/alerts/history")).andExpect(status().isUnauthorized());
    }
}
