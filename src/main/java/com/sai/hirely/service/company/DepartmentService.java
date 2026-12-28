package com.sai.hirely.service.company;

import com.sai.hirely.dto.company.DepartmentRequest;
import com.sai.hirely.models.company.Company;
import com.sai.hirely.models.company.Department;
import com.sai.hirely.repository.company.DepartmentRepo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import com.sai.hirely.exceptions.company.EntityNotFoundException;

@Service
public class DepartmentService {
    private final DepartmentRepo departmentRepo;
    private final CompanyService companyService;

    @Autowired
    public DepartmentService(DepartmentRepo departmentRepo, CompanyService companyService) {
        this.departmentRepo = departmentRepo;
        this.companyService = companyService;
    }

    @Transactional(readOnly = true)
    public Department findById(Long id) throws EntityNotFoundException {
        return departmentRepo.findById(id).orElseThrow(
                () -> new EntityNotFoundException("Department", id)
        );
    }

    @Transactional
    public Department addDepartment(Department entity, Long companyId) {
        if (companyId != null) {
            Company company = companyService.findById(companyId);
            entity.setCompany(company);
        }
        return departmentRepo.save(entity);
    }

    /** A department that belongs to the given company; anyone else's department is "not found". */
    @Transactional(readOnly = true)
    public Department findOwned(Long id, Long companyId) throws EntityNotFoundException {
        return departmentRepo.findByIdAndCompanyId(id, companyId).orElseThrow(
                () -> new EntityNotFoundException("Department", id)
        );
    }

    /** Renames a department. The owning company cannot be changed through this call. */
    @Transactional
    public Department updateDepartment(Long id, Long companyId, DepartmentRequest request) throws EntityNotFoundException {
        Department department = findOwned(id, companyId);
        department.setName(request.name());
        return department;
    }

    /** Loads then deletes (not a bulk delete) so the cascade to the department's hiring managers still runs. */
    @Transactional
    public void deleteDepartment(Long id, Long companyId) throws EntityNotFoundException {
        departmentRepo.delete(findOwned(id, companyId));
    }
}
