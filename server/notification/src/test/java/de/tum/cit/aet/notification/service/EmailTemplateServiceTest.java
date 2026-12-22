package de.tum.cit.aet.notification.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.test.util.ReflectionTestUtils;

class EmailTemplateServiceTest {

  private EmailTemplateService service;

  @BeforeEach
  void setUp() {
    service = new EmailTemplateService(new DefaultResourceLoader());
    ReflectionTestUtils.setField(service, "heliosClientUrl", "https://helios.example");
  }

  @Test
  void branchLinkUsesTheRealBranchNameOfAnEscapedValue() {
    Map<String, Object> parameters = failureParameters("feat/a&amp;b c");

    String html = service.processTemplate("deployment-failure", parameters);

    assertThat(parameters).containsEntry("sourceBranchUrl", "feat%2Fa%26b%20c");
    assertThat(html)
        .contains("https://helios.example/repo/7/ci-cd/branch/feat%2Fa%26b%20c\"")
        .contains(">feat/a&amp;b c</a>");
  }

  @Test
  void branchLinkEncodesAPlainBranchName() {
    Map<String, Object> parameters = failureParameters("main");

    service.processTemplate("deployment-failure", parameters);

    assertThat(parameters).containsEntry("sourceBranchUrl", "main");
  }

  private static Map<String, Object> failureParameters(String sourceBranch) {
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("repositoryId", 7);
    parameters.put("repositoryName", "ls1intum/Helios");
    parameters.put("sourceBranch", sourceBranch);
    parameters.put("environment", "test-1");
    return parameters;
  }
}
