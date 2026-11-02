package lawpal.lawpal.domain.chat.dto.request;

import jakarta.validation.constraints.NotBlank;
import java.util.UUID;

public record FailedChatJobRequest(
        @NotBlank String errorMessage,
        UUID attemptId
) {
}
