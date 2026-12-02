package com.fieldward.mentor;

import com.fieldward.account.AccountPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/mentor/desktop-diagnoses")
class StudentDiagnosisController {
    private final StudentDiagnoses service;
    StudentDiagnosisController(StudentDiagnoses service) { this.service=service; }

    record Start(@NotBlank String accountId,@NotBlank @Size(max=80) String directionId,
                 @NotNull @Pattern(regexp="PHONE|VIDEO") String mode,@NotNull UUID requestId,@AssertTrue boolean consent) {}
    record Binding(@NotBlank String accountId, UUID requestId) {}
    record Answer(@NotBlank String accountId,@NotNull @Min(0) Integer revision,@NotNull UUID requestId,
                  @NotBlank @Size(max=320) String points) {}
    record Finish(@NotBlank String accountId,@Size(max=120) String presentation) {}

    @GetMapping("/current")
    StudentDiagnoses.Availability current(@AuthenticationPrincipal AccountPrincipal student,@RequestParam String accountId,
                                           @RequestParam String directionId) {
        CareerController.requireOwner(student,accountId);
        return service.current(student.accountId(),directionId);
    }
    @PostMapping
    StudentDiagnoses.View start(@AuthenticationPrincipal AccountPrincipal student,@Valid @RequestBody Start input) {
        CareerController.requireOwner(student,input.accountId());
        return service.start(student.accountId(),input.directionId(),input.mode(),input.requestId());
    }
    @PostMapping("/{id}/question")
    StudentDiagnoses.View question(@AuthenticationPrincipal AccountPrincipal student,@PathVariable UUID id,@Valid @RequestBody Binding input) {
        CareerController.requireOwner(student,input.accountId());
        UUID request = input.requestId()==null ? id : input.requestId();
        var replay = service.admit(student.accountId(),id,request,null,null);
        return replay==null ? dispatch(id,request,() -> service.question(student.accountId(),id,request)) : replay;
    }
    @PostMapping("/{id}/answers")
    StudentDiagnoses.View answer(@AuthenticationPrincipal AccountPrincipal student,@PathVariable UUID id,@Valid @RequestBody Answer input) {
        CareerController.requireOwner(student,input.accountId());
        var replay = service.admit(student.accountId(),id,input.requestId(),input.revision(),input.points());
        return replay==null ? dispatch(id,input.requestId(),() -> service.answer(student.accountId(),id,input.revision(),
                input.requestId(),input.points())) : replay;
    }
    private StudentDiagnoses.View dispatch(UUID id,UUID request,java.util.function.Supplier<StudentDiagnoses.View> work) {
        try {
            return work.get();
        } catch (RuntimeException error) {
            service.releaseDispatch(id,request);
            throw error;
        }
    }
    @PostMapping("/{id}/complete")
    DiagnosisReports.Report complete(@AuthenticationPrincipal AccountPrincipal student,@PathVariable UUID id,@Valid @RequestBody Finish input) {
        CareerController.requireOwner(student,input.accountId());
        return service.complete(student.accountId(),id,input.presentation());
    }
}
