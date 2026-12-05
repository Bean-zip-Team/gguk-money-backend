package com.ggukmoney.beanzip.domain.friend.dto.response;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "초대 확인 모달에 띄울 값이에요.")
public record InvitePreviewResponse(
        @Schema(description = "초대한 사람이에요. 모달의 \"○○님과 친구가 될까요?\"에 이름을 써요.")
        FriendProfileResponse inviter,
        @Schema(description = "이미 친구인지예요. `true`면 모달을 띄우지 않고 보관한 초대 코드를 지워요.", example = "false")
        boolean alreadyFriends
) {
}
