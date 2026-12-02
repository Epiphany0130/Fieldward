package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/career")
class CareerController {
    private final CareerPlans plans;
    private final CapabilityService capabilities;

    private final DiagnosisReports diagnoses;

    CareerController(CareerPlans plans, CapabilityService capabilities, DiagnosisReports diagnoses) {
        this.diagnoses = diagnoses;
        this.capabilities = capabilities;
        this.plans = plans;
    }

    @GetMapping
    CareerPlans.State get(@AuthenticationPrincipal AccountPrincipal student) {
        return plans.state(student.accountId());
    }

    @GetMapping("/directions/{directionId}/route")
    DiagnosisReports.LearningRoute route(@AuthenticationPrincipal AccountPrincipal student,
                                           @PathVariable String directionId) {
        return diagnoses.learningRoute(student.accountId(), directionId);
    }

    @GetMapping("/capabilities/{capabilityId}/evidence")
    List<CapabilityService.Evidence> history(@AuthenticationPrincipal AccountPrincipal student,
                                                      @PathVariable String capabilityId) {
        return capabilities.history(student.accountId(), capabilityId);
    }

    @GetMapping("/assessment/{id}")
    CareerPlans.Summary archived(@AuthenticationPrincipal AccountPrincipal student, @PathVariable @Positive long id) {
        var result = plans.archived(student.accountId(), id);
        if (result == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "找不到该分析结果");
        return result;
    }

    @PostMapping("/exploration")
    CareerPlans.ExplorationState explore(@AuthenticationPrincipal AccountPrincipal student, @Valid @RequestBody AccountInput input) {
        requireOwner(student, input.accountId());
        return plans.beginExploration(student.accountId());
    }

    @PostMapping("/assessment")
    CareerPlans.Summary analyze(@AuthenticationPrincipal AccountPrincipal student, @Valid @RequestBody Input input) {
        if (!Long.toString(student.accountId()).equals(input.accountId())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前登录账号已变更，请重新登录后继续");
        }
        return plans.start(student.accountId(), input.resumeVersion(), input.directionId());
    }

    static void requireOwner(AccountPrincipal student, String expected) {
        if (student == null || !Long.toString(student.accountId()).equals(expected))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "当前登录账号已变更，请重新登录后继续");
    }

    record AccountInput(@NotBlank @Pattern(regexp = "[0-9]{1,19}") String accountId) {}
    record Input(@NotBlank @Pattern(regexp = "[0-9]{1,19}") String accountId,
                 @NotNull @Positive Long resumeVersion, @NotBlank @Pattern(regexp = "[a-z][a-z0-9-]{0,39}") String directionId) {}
}
