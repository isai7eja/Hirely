package com.sai.hirely.apis.company;

import com.sai.hirely.dto.company.DepartmentRequest;
import com.sai.hirely.dto.company.DepartmentResponse;
import com.sai.hirely.mappers.DepartmentMapper;
import com.sai.hirely.service.company.DepartmentService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.sai.hirely.security.CurrentUser;
import com.sai.hirely.security.details.AccountType;
import com.sai.hirely.security.details.CustomUserDetails;

@RestController
@RequestMapping("/api/departments")
public class DepartmentApi {
    private final DepartmentService departmentService;
    private final DepartmentMapper departmentMapper;

    @Autowired
    public DepartmentApi(DepartmentService departmentService, DepartmentMapper departmentMapper) {
        this.departmentService = departmentService;
        this.departmentMapper = departmentMapper;
    }

    // All department endpoints are COMPANY-only and scoped to the caller's own company.
    // The company id always comes from the token; any companyId in the request body is ignored.

    @GetMapping("/{id}")
    public ResponseEntity<DepartmentResponse> getDepartment(@AuthenticationPrincipal CustomUserDetails user, @PathVariable Long id) {
        CurrentUser.require(user, AccountType.COMPANY);
        return ResponseEntity.status(HttpStatus.OK)
                .body(departmentMapper.toResponse(departmentService.findOwned(id, user.getId())));
    }

    @PostMapping
    public ResponseEntity<DepartmentResponse> addDepartment(
            @AuthenticationPrincipal CustomUserDetails user,
            @RequestBody DepartmentRequest request
    ) {
        CurrentUser.require(user, AccountType.COMPANY);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(
                        departmentMapper.toResponse(
                                departmentService.addDepartment(
                                        departmentMapper.toEntity(request),
                                        user.getId()
                                )
                        )
                );
    }

    @PatchMapping("/{id}")
    public ResponseEntity<DepartmentResponse> updateDepartment(
            @AuthenticationPrincipal CustomUserDetails user,
            @PathVariable Long id,
            @RequestBody DepartmentRequest request
    ) {
        CurrentUser.require(user, AccountType.COMPANY);
        return ResponseEntity.status(HttpStatus.OK).body(
                departmentMapper.toResponse(departmentService.updateDepartment(id, user.getId(), request))
        );
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deleteDepartment(@AuthenticationPrincipal CustomUserDetails user, @PathVariable Long id) {
        CurrentUser.require(user, AccountType.COMPANY);
        departmentService.deleteDepartment(id, user.getId());
        return ResponseEntity.status(HttpStatus.NO_CONTENT).build();
    }
}
