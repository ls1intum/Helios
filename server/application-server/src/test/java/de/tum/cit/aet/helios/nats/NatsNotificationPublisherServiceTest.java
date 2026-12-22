package de.tum.cit.aet.helios.nats;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.tum.cit.aet.helios.notification.NotificationConfig;
import de.tum.cit.aet.helios.notification.NotificationPreference;
import de.tum.cit.aet.helios.notification.NotificationPreferenceRepository;
import de.tum.cit.aet.helios.notification.email.DeploymentApprovalRequestPayload;
import de.tum.cit.aet.helios.notification.email.DeploymentFailurePayload;
import de.tum.cit.aet.helios.notification.email.EmailNotificationPayload;
import de.tum.cit.aet.helios.user.User;
import de.tum.cit.aet.helios.util.NotificationEligibilityService;
import io.nats.client.Connection;
import io.nats.client.Message;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.env.Environment;
import org.springframework.test.util.ReflectionTestUtils;

/** The deployment emails go through the per-user gates of the publisher. */
@ExtendWith(MockitoExtension.class)
class NatsNotificationPublisherServiceTest {

  @Mock private NotificationConfig notificationConfig;
  @Mock private NotificationPreferenceRepository preferenceRepository;
  @Mock private Environment springEnvironment;
  @Mock private Connection natsConnection;

  private NatsNotificationPublisherService publisher;
  private User user;

  @BeforeEach
  void setUp() {
    NotificationEligibilityService eligibility =
        new NotificationEligibilityService(preferenceRepository, springEnvironment);
    ReflectionTestUtils.setField(eligibility, "heliosDevelopers", Set.of());
    publisher =
        new NatsNotificationPublisherService(new ObjectMapper(), notificationConfig, eligibility);
    ReflectionTestUtils.setField(publisher, "isNatsEnabled", true);
    ReflectionTestUtils.setField(publisher, "natsConnection", natsConnection);
    lenient().when(notificationConfig.isEnabled()).thenReturn(true);

    user = new User();
    user.setId(1L);
    user.setLogin("alice");
    user.setNotificationEmail("alice@example.org");
    user.setNotificationsEnabled(true);
  }

  static Stream<EmailNotificationPayload> deploymentPayloads() {
    return Stream.of(
        new DeploymentApprovalRequestPayload(
            "alice", "staging-1", "ls1intum/repo", "42", "7", "bob", "main", "abc"),
        new DeploymentFailurePayload("alice", "main", "", "staging-1", "42", "ls1intum/repo"));
  }

  @ParameterizedTest
  @MethodSource("deploymentPayloads")
  void send_preferenceEnabled_publishes(EmailNotificationPayload payload) {
    when(preferenceRepository.findByUserAndType(user, payload.type()))
        .thenReturn(Optional.of(new NotificationPreference(user, payload.type(), true)));

    publisher.send(user, payload);

    verify(natsConnection).publish(any(Message.class));
  }

  @ParameterizedTest
  @MethodSource("deploymentPayloads")
  void send_preferenceDisabled_publishesNothing(EmailNotificationPayload payload) {
    when(preferenceRepository.findByUserAndType(user, payload.type()))
        .thenReturn(Optional.of(new NotificationPreference(user, payload.type(), false)));

    publisher.send(user, payload);

    verify(natsConnection, never()).publish(any(Message.class));
  }

  @ParameterizedTest
  @MethodSource("deploymentPayloads")
  void send_notificationsDisabledForUser_publishesNothing(EmailNotificationPayload payload) {
    user.setNotificationsEnabled(false);

    publisher.send(user, payload);

    verify(natsConnection, never()).publish(any(Message.class));
  }
}
