package lawpal.lawpal.domain.chat.dto.request;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record ChatJobAttemptRequest(@NotNull UUID attemptId) {}
