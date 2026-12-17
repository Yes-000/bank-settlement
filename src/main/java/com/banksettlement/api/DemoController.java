package com.banksettlement.api;
import com.banksettlement.application.DemoSeedService;
import org.springframework.web.bind.annotation.*;
import java.util.List;

/** 화면 데모 시드. 명시적으로 호출했을 때만 데모 계좌/거래/정산을 만든다(멱등). */
@RestController
@RequestMapping("/api/demo")
public class DemoController {
    private final DemoSeedService demoSeedService;
    public DemoController(DemoSeedService demoSeedService) { this.demoSeedService = demoSeedService; }

    public record SeedResponse(boolean alreadySeeded, Long myAccountId, Long settlementId,
                               List<Dtos.AccountResponse> accounts) {}

    @PostMapping("/seed")
    public SeedResponse seed() {
        DemoSeedService.SeedResult result = demoSeedService.seed();
        return new SeedResponse(result.alreadySeeded(), result.myAccountId(), result.settlementId(),
                result.accounts().stream().map(Dtos.AccountResponse::from).toList());
    }
}
