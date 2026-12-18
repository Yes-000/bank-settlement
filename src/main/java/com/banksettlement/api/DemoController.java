package com.banksettlement.api;
import com.banksettlement.application.DemoSeedService;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/**
 * 화면 데모 시드. demo 프로필 + 관리자 토큰 + confirm=true 일 때만 돈다(AdminAuthFilter + 서비스 이중 확인).
 * 시드는 그날 정산까지 실행하므로, 실수로 눌러 전체 PENDING이 정산되는 일이 없게 명시 확인을 요구한다.
 */
@RestController
@RequestMapping("/api/demo")
public class DemoController {
    private final DemoSeedService demoSeedService;
    public DemoController(DemoSeedService demoSeedService) { this.demoSeedService = demoSeedService; }

    public record SeedResponse(boolean alreadySeeded, Long myAccountId, Long settlementId,
                               List<Dtos.AccountResponse> accounts) {}

    @PostMapping("/seed")
    public SeedResponse seed(@RequestParam(defaultValue = "false") boolean confirm) {
        DemoSeedService.SeedResult result = demoSeedService.seed(confirm);
        return new SeedResponse(result.alreadySeeded(), result.myAccountId(), result.settlementId(),
                result.accounts().stream().map(Dtos.AccountResponse::from).toList());
    }
}
