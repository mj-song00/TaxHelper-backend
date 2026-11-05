package lawpal.lawpal.domain.chat.dto.response;

import java.util.List;
import java.util.UUID;

public record ChatJobRecoveryResponse(List<UUID> jobIds, long nextCursor) {}
