package com.sai.hirely.security;

import com.sai.hirely.exceptions.company.EntityNotFoundException;
import com.sai.hirely.models.job.JobPosting;
import com.sai.hirely.security.details.AccountType;
import com.sai.hirely.security.details.CustomUserDetails;

/**
 * Single definition of "who may manage a job posting": the company that owns it, or the
 * hiring manager it is assigned to.
 *
 * Account ids overlap across the three account tables, so an id is only meaningful together
 * with the account type; that is why both are checked here.
 *
 * Use this when the job is already loaded. When you can, prefer an owner-scoped query
 * (e.g. JobPostingRepo.findByIdAndCompanyId) so the database does the filtering.
 */
public final class JobAccess {
    private JobAccess() {
    }

    public static boolean canManage(JobPosting job, CustomUserDetails user) {
        if (job == null || user == null) {
            return false;
        }
        if (user.getType() == AccountType.COMPANY) {
            return job.getCompany() != null && job.getCompany().getId().equals(user.getId());
        }
        if (user.getType() == AccountType.HIRING_MANAGER) {
            return job.getHiringManager() != null && job.getHiringManager().getId().equals(user.getId());
        }
        return false;
    }

    /** Throws "not found" (404), so a caller cannot tell a job they don't own from one that doesn't exist. */
    public static void assertCanManage(JobPosting job, CustomUserDetails user) {
        if (!canManage(job, user)) {
            throw new EntityNotFoundException("JobPosting", job == null ? null : job.getId());
        }
    }
}
