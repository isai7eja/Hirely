package com.sai.hirely;

import com.sai.hirely.models.candidate.Candidate;
import com.sai.hirely.models.company.Company;
import com.sai.hirely.models.company.Department;
import com.sai.hirely.models.company.HiringManager;
import com.sai.hirely.models.job.JobApplication;
import com.sai.hirely.models.job.JobPosting;
import com.sai.hirely.repository.candidate.CandidateRepo;
import com.sai.hirely.repository.company.CompanyRepo;
import com.sai.hirely.repository.company.DepartmentRepo;
import com.sai.hirely.repository.company.HiringManagerRepo;
import com.sai.hirely.repository.job.JobApplicationRepo;
import com.sai.hirely.repository.job.JobPostingRepo;
import com.sai.hirely.security.JwtService;
import com.sai.hirely.security.details.AccountType;
import com.sai.hirely.security.details.CustomUserDetails;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who-may-do-what checks, run against the seeded database (scripts/seed-db.sh).
 *
 * Seeded accounts cannot log in (placeholder password hash), so tokens are minted with the
 * app's own JwtService for real seeded accounts; JwtFilter then loads them from the DB as usual.
 * Every test is @Transactional, so MockMvc requests share the test transaction and are rolled
 * back: the seed data is left untouched.
 */
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class AccessControlTest {

    @Autowired MockMvc mvc;
    @Autowired JwtService jwtService;
    @Autowired JobPostingRepo jobRepo;
    @Autowired JobApplicationRepo applicationRepo;
    @Autowired CompanyRepo companyRepo;
    @Autowired HiringManagerRepo hiringManagerRepo;
    @Autowired DepartmentRepo departmentRepo;
    @Autowired CandidateRepo candidateRepo;

    // fixtures, picked from the seeded data
    JobPosting job;                 // has a company and an assigned hiring manager
    Company owner, stranger;        // owner = job's company; stranger = any other company
    HiringManager assignedManager;  // job's hiring manager
    HiringManager otherManager;     // a different manager
    Candidate candidate, otherCandidate;
    JobApplication application;     // an application, applied by `candidate`
    Department ownersDepartment;    // a department of `owner`

    @BeforeEach
    void pickFixtures() {
        job = jobRepo.findAll().stream().filter(j -> j.getHiringManager() != null).findFirst().orElseThrow();
        owner = job.getCompany();
        stranger = companyRepo.findAll().stream().filter(c -> !c.getId().equals(owner.getId())).findFirst().orElseThrow();
        assignedManager = job.getHiringManager();
        otherManager = hiringManagerRepo.findAll().stream()
                .filter(m -> !m.getId().equals(assignedManager.getId())).findFirst().orElseThrow();
        application = applicationRepo.findAll().stream().findFirst().orElseThrow();
        candidate = application.getCandidate();
        otherCandidate = candidateRepo.findAll().stream()
                .filter(c -> !c.getId().equals(candidate.getId())).findFirst().orElseThrow();
        ownersDepartment = departmentRepo.findAll().stream()
                .filter(d -> d.getCompany() != null && d.getCompany().getId().equals(owner.getId())).findFirst().orElseThrow();
    }

    // ---- tokens -------------------------------------------------------------------------------

    private String token(AccountType type, Long id, String email) {
        return jwtService.generateToken(new CustomUserDetails(
                id, email, "ignored", List.of(new SimpleGrantedAuthority("ROLE_" + type.name())), type));
    }
    private String company(Company c) { return token(AccountType.COMPANY, c.getId(), c.getEmail()); }
    private String manager(HiringManager m) { return token(AccountType.HIRING_MANAGER, m.getId(), m.getEmail()); }
    private String candidate(Candidate c) { return token(AccountType.CANDIDATE, c.getId(), c.getEmail()); }

    private int send(MockHttpServletRequestBuilder request, String token) throws Exception {
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return mvc.perform(request).andReturn().getResponse().getStatus();
    }
    private int send(MockHttpServletRequestBuilder request, String token, String json) throws Exception {
        return send(request.contentType(MediaType.APPLICATION_JSON).content(json), token);
    }

    // ---- S3: deleting a job posting ----------------------------------------------------------

    @Test
    void jobDelete_anonymousIsRejected() throws Exception {
        assertThat(send(MockMvcRequestBuilders.delete("/api/post-job/" + job.getId()), null)).isIn(401, 403);
        assertThat(jobRepo.existsById(job.getId())).isTrue();
    }

    @Test
    void jobDelete_candidateIsForbidden() throws Exception {
        assertThat(send(MockMvcRequestBuilders.delete("/api/post-job/" + job.getId()), candidate(candidate))).isEqualTo(403);
        assertThat(jobRepo.existsById(job.getId())).isTrue();
    }

    @Test
    void jobDelete_otherCompanyGetsNotFoundAndNothingIsDeleted() throws Exception {
        assertThat(send(MockMvcRequestBuilders.delete("/api/post-job/" + job.getId()), company(stranger))).isEqualTo(404);
        assertThat(jobRepo.existsById(job.getId())).isTrue();
    }

    @Test
    void jobDelete_otherHiringManagerGetsNotFoundAndNothingIsDeleted() throws Exception {
        assertThat(send(MockMvcRequestBuilders.delete("/api/post-job/" + job.getId()), manager(otherManager))).isEqualTo(404);
        assertThat(jobRepo.existsById(job.getId())).isTrue();
    }

    // The positive cases use a job with no applications: deleting a job that has applications with
    // interview rounds currently fails on the job_rounds foreign key (cascade gap, unrelated to who
    // is allowed to delete; see docs/scale.md D11).
    private JobPosting jobWithoutApplications() {
        java.util.Set<Long> jobsWithApplications = applicationRepo.findAll().stream()
                .map(a -> a.getJobPosting().getId()).collect(java.util.stream.Collectors.toSet());
        return jobRepo.findAll().stream()
                .filter(j -> j.getHiringManager() != null && !jobsWithApplications.contains(j.getId()))
                .findFirst().orElseThrow();
    }

    @Test
    void jobDelete_owningCompanyCanDelete() throws Exception {
        JobPosting target = jobWithoutApplications();
        assertThat(send(MockMvcRequestBuilders.delete("/api/post-job/" + target.getId()), company(target.getCompany()))).isEqualTo(204);
        assertThat(jobRepo.existsById(target.getId())).isFalse();
    }

    @Test
    void jobDelete_assignedHiringManagerCanDelete() throws Exception {
        JobPosting target = jobWithoutApplications();
        assertThat(send(MockMvcRequestBuilders.delete("/api/post-job/" + target.getId()), manager(target.getHiringManager()))).isEqualTo(204);
        assertThat(jobRepo.existsById(target.getId())).isFalse();
    }

    // ---- departments (previously unprotected) -------------------------------------------------

    @Test
    void departments_candidateCannotTouchThem() throws Exception {
        String t = candidate(candidate);
        long id = ownersDepartment.getId();
        assertThat(send(MockMvcRequestBuilders.delete("/api/departments/" + id), t)).isEqualTo(403);
        assertThat(send(MockMvcRequestBuilders.patch("/api/departments/" + id), t, "{\"name\":\"x\"}")).isEqualTo(403);
        assertThat(send(MockMvcRequestBuilders.post("/api/departments"), t,
                "{\"name\":\"x\",\"companyId\":" + owner.getId() + "}")).isEqualTo(403);
        assertThat(departmentRepo.existsById(id)).isTrue();
    }

    @Test
    void departments_otherCompanyCannotRenameOrDelete() throws Exception {
        String t = company(stranger);
        long id = ownersDepartment.getId();
        String originalName = ownersDepartment.getName();
        assertThat(send(MockMvcRequestBuilders.patch("/api/departments/" + id), t,
                "{\"name\":\"hijacked\",\"companyId\":" + stranger.getId() + "}")).isEqualTo(404);
        assertThat(send(MockMvcRequestBuilders.delete("/api/departments/" + id), t)).isEqualTo(404);
        Department reloaded = departmentRepo.findById(id).orElseThrow();
        assertThat(reloaded.getName()).isEqualTo(originalName);
        assertThat(reloaded.getCompany().getId()).isEqualTo(owner.getId());
    }

    @Test
    void departments_createIgnoresTheCompanyIdInTheBody() throws Exception {
        String name = "zz-access-test-dept";
        // `stranger` asks for a department under `owner`; it must be created under `stranger`
        assertThat(send(MockMvcRequestBuilders.post("/api/departments"), company(stranger),
                "{\"name\":\"" + name + "\",\"companyId\":" + owner.getId() + "}")).isEqualTo(201);
        List<Department> created = departmentRepo.findAll().stream().filter(d -> name.equals(d.getName())).toList();
        assertThat(created).hasSize(1);
        assertThat(created.get(0).getCompany().getId()).isEqualTo(stranger.getId());
    }

    @Test
    void departments_ownerCanRenameButNotMoveItToAnotherCompany() throws Exception {
        assertThat(send(MockMvcRequestBuilders.patch("/api/departments/" + ownersDepartment.getId()), company(owner),
                "{\"name\":\"renamed\",\"companyId\":" + stranger.getId() + "}")).isEqualTo(200);
        Department reloaded = departmentRepo.findById(ownersDepartment.getId()).orElseThrow();
        assertThat(reloaded.getName()).isEqualTo("renamed");
        assertThat(reloaded.getCompany().getId()).isEqualTo(owner.getId());
    }

    // ---- hiring managers ---------------------------------------------------------------------

    @Test
    void hiringManagerRead_isLimitedToSelfOrOwnCompany() throws Exception {
        long inOwner = assignedManager.getHiringDepartment().getCompany().getId();
        Company managersCompany = companyRepo.findById(inOwner).orElseThrow();
        Company outsider = companyRepo.findAll().stream().filter(c -> !c.getId().equals(inOwner)).findFirst().orElseThrow();
        String url = "/api/hiring-managers/" + assignedManager.getId();

        assertThat(send(MockMvcRequestBuilders.get(url), manager(assignedManager))).isEqualTo(200);   // self
        assertThat(send(MockMvcRequestBuilders.get(url), company(managersCompany))).isEqualTo(200);   // their company
        assertThat(send(MockMvcRequestBuilders.get(url), manager(otherManager))).isEqualTo(404);      // another manager
        assertThat(send(MockMvcRequestBuilders.get(url), company(outsider))).isEqualTo(404);          // another company
        assertThat(send(MockMvcRequestBuilders.get(url), candidate(candidate))).isEqualTo(403);       // wrong account type
    }

    @Test
    void hiringManager_cannotMoveThemselvesIntoAnotherCompany() throws Exception {
        Long myCompany = assignedManager.getHiringDepartment().getCompany().getId();
        Department foreign = departmentRepo.findAll().stream()
                .filter(d -> d.getCompany() != null && !d.getCompany().getId().equals(myCompany)).findFirst().orElseThrow();
        String body = "{\"firstName\":\"A\",\"lastName\":\"B\",\"gender\":null,\"email\":\"" + assignedManager.getEmail()
                + "\",\"departmentId\":" + foreign.getId() + "}";
        assertThat(send(MockMvcRequestBuilders.patch("/api/hiring-managers/" + assignedManager.getId()),
                manager(assignedManager), body)).isEqualTo(404);
    }

    @Test
    void company_cannotRemoveAnotherCompaniesHiringManager() throws Exception {
        Long managersCompany = assignedManager.getHiringDepartment().getCompany().getId();
        Company outsider = companyRepo.findAll().stream().filter(c -> !c.getId().equals(managersCompany)).findFirst().orElseThrow();
        assertThat(send(MockMvcRequestBuilders.delete("/api/companies/me/hiring-managers/" + assignedManager.getId()),
                company(outsider))).isEqualTo(404);
        assertThat(hiringManagerRepo.existsById(assignedManager.getId())).isTrue();
    }

    // ---- applications ------------------------------------------------------------------------

    @Test
    void application_statusChange_onlyByTheJobsCompanyOrManager() throws Exception {
        Company jobsCompany = application.getJobPosting().getCompany();
        Company outsider = companyRepo.findAll().stream().filter(c -> !c.getId().equals(jobsCompany.getId())).findFirst().orElseThrow();
        String url = "/api/applications/" + application.getId();
        String body = "{\"status\":\"SCREENING\"}";

        assertThat(send(MockMvcRequestBuilders.patch(url), company(outsider), body)).isEqualTo(404);
        assertThat(send(MockMvcRequestBuilders.patch(url), candidate(candidate), body)).isEqualTo(403);
        assertThat(send(MockMvcRequestBuilders.patch(url), company(jobsCompany), body)).isEqualTo(200);
    }

    @Test
    void application_candidateCanOnlySeeAndWithdrawTheirOwn() throws Exception {
        String url = "/api/apply/" + application.getId();
        assertThat(send(MockMvcRequestBuilders.get(url), candidate(candidate))).isEqualTo(200);
        assertThat(send(MockMvcRequestBuilders.get(url), candidate(otherCandidate))).isEqualTo(404);
        assertThat(send(MockMvcRequestBuilders.delete(url), candidate(otherCandidate))).isEqualTo(404);
        assertThat(applicationRepo.existsById(application.getId())).isTrue();
    }

    // ---- accounts and the default rule -------------------------------------------------------

    @Test
    void candidate_cannotDeleteAnotherCandidate() throws Exception {
        assertThat(send(MockMvcRequestBuilders.delete("/api/candidates/" + otherCandidate.getId()), candidate(candidate))).isEqualTo(403);
        assertThat(candidateRepo.existsById(otherCandidate.getId())).isTrue();
    }

    @Test
    void company_cannotUseCandidateEndpoints() throws Exception {
        assertThat(send(MockMvcRequestBuilders.get("/api/candidates/me"), company(owner))).isEqualTo(403);
    }

    @Test
    void unlistedRoutes_areDeniedEvenForLoggedInUsers() throws Exception {
        assertThat(send(MockMvcRequestBuilders.get("/api/not-a-listed-route"), candidate(candidate))).isEqualTo(403);
        assertThat(send(MockMvcRequestBuilders.delete("/api/post-job/1/extra/segments"), company(owner))).isEqualTo(403);
    }

    @Test
    void publicRoutes_stayPublic() throws Exception {
        assertThat(send(MockMvcRequestBuilders.get("/api/catalog/skills"), null)).isEqualTo(200);
        assertThat(send(MockMvcRequestBuilders.get("/api/post-job/" + job.getId()), null)).isEqualTo(200);
        assertThat(send(MockMvcRequestBuilders.get("/api/companies"), null)).isEqualTo(200);
    }
}
