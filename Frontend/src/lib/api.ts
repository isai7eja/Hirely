import type { Company, Job } from "@/types";

const API_URL = import.meta.env.VITE_API_URL ?? "http://localhost:8081";

// ---------------------------------------------------------------------------------------------
// Session. The short-lived access token is kept in memory only (a page reload drops it; an XSS bug
// cannot copy it out of localStorage). The long-lived refresh token is an httpOnly cookie the browser
// sends to /auth/refresh by itself. "hirely-role" in localStorage is only a UI hint, not a credential.
// ---------------------------------------------------------------------------------------------
const ROLE_KEY = "hirely-role";
let accessToken: string | null = null;
let refreshInFlight: Promise<RefreshResult> | null = null;

type RefreshResult = "ok" | "denied" | "unreachable";

function emitAuthChange() {
  if (typeof window !== "undefined") window.dispatchEvent(new Event("hirely-auth-change"));
}

function tokenExpired(token: string, skewMs = 10_000): boolean {
  try {
    const payload = JSON.parse(atob(token.split(".")[1] ?? ""));
    return typeof payload.exp !== "number" || payload.exp * 1000 - skewMs < Date.now();
  } catch {
    return true;
  }
}

/** Forget the session in this browser (does not tell the server; see signOut). */
export function clearSession() {
  accessToken = null;
  if (typeof window !== "undefined") {
    localStorage.removeItem(ROLE_KEY);
    localStorage.removeItem("hirely-token"); // legacy key from before refresh tokens
  }
  emitAuthChange();
}

/**
 * Trade the refresh cookie for a new access token. Single-flight: concurrent callers share one request,
 * which matters because the server rotates the cookie on every use.
 */
export function refreshSession(): Promise<RefreshResult> {
  if (!refreshInFlight) {
    refreshInFlight = (async (): Promise<RefreshResult> => {
      try {
        const res = await fetch(`${API_URL}/auth/refresh`, { method: "POST", credentials: "include" });
        if (res.status === 401 || res.status === 403) return "denied";
        if (!res.ok) return "unreachable";
        const body = await res.json();
        accessToken = body.token;
        return "ok";
      } catch {
        return "unreachable";
      } finally {
        refreshInFlight = null;
      }
    })();
  }
  return refreshInFlight;
}

/** True if there is a usable access token, refreshing from the cookie when needed (e.g. after a reload). */
export async function ensureSession(): Promise<boolean> {
  if (accessToken && !tokenExpired(accessToken)) return true;
  return (await refreshSession()) === "ok";
}

/** Route guard helper: right role hint AND a live session. */
export async function sessionHasRole(roles: Array<"candidate" | "hiring" | "company">): Promise<boolean> {
  if (typeof window === "undefined") return true;
  const role = localStorage.getItem(ROLE_KEY) as "candidate" | "hiring" | "company" | null;
  if (!role || !roles.includes(role)) return false;
  return ensureSession();
}

/** Sign out this device: revoke the refresh token server-side, then forget locally. */
export async function signOut() {
  try {
    await fetch(`${API_URL}/auth/logout`, { method: "POST", credentials: "include" });
  } catch {
    // Offline: still clear locally. The server-side token simply expires on its own.
  }
  clearSession();
}

/** Sign out every device of this account. */
export async function signOutEverywhere() {
  try {
    await authedFetch("/auth/logout-all", { method: "POST" });
  } finally {
    clearSession();
  }
}

// login/signup/refresh/logout are not retried through the refresh flow
const AUTH_PATH = /^\/(login|signup|auth\/(refresh|logout))(\/|$)/;

/** fetch() with the bearer token, the cookie jar, and one transparent refresh-and-retry on 401. */
async function authedFetch(path: string, init: RequestInit = {}): Promise<Response> {
  const send = () => {
    const headers = new Headers(init.headers);
    if (accessToken) headers.set("Authorization", `Bearer ${accessToken}`);
    return fetch(`${API_URL}${path}`, { ...init, headers, credentials: "include" });
  };
  let response = await send();
  if (response.status === 401 && !AUTH_PATH.test(path)) {
    const result = await refreshSession();
    if (result === "ok") {
      response = await send();
    }
    if (response.status === 401 && result !== "unreachable") {
      clearSession();
      if (typeof window !== "undefined" && !["/signin", "/signup", "/"].includes(window.location.pathname)) {
        window.location.href = "/signin";
      }
    }
  }
  return response;
}

export function slugify(value: string) {
  return value
    .toLowerCase()
    .trim()
    .replace(/[^a-z0-9]+/g, "-")
    .replace(/(^-|-$)/g, "");
}

function locationLabel(location?: { country?: string; state?: string; city?: string }): string {
  if (!location) return "India";
  const parts = [location.city, location.state, location.country].filter(Boolean);
  return parts.length > 0 ? parts.join(", ") : "India";
}

function money(value?: number): string {
  if (value == null || value === 0) return "Salary not listed";
  return `₹${value.toLocaleString("en-IN")}`;
}

type ApiJobCard = {
  id: number;
  title: string;
  salaryLower?: number;
  salaryHigher?: number;
  postedAt?: string;
  workMode?: string;
  companyName?: string;
};

type ApiJob = ApiJobCard & {
  description?: string;
  location?: { country?: string; state?: string; city?: string };
  type?: string;
  role?: { name?: string };
  jobSkillRequirements?: { name: string; required: boolean }[];
  minimumExperienceInMonths?: number;
};

type ApiCompany = {
  id: number;
  name: string;
  companyProfileUrl?: string;
  location?: { country?: string; state?: string; city?: string };
  industry?: { id?: number; name?: string };
};

function toJob(job: ApiJob): Job {
  const remote = job.workMode?.toLowerCase().includes("remote") ?? false;
  const low = job.salaryLower ?? undefined;
  const high = job.salaryHigher ?? undefined;
  return {
    id: String(job.id),
    title: job.title,
    company: job.companyName ?? "Company",
    companySlug: slugify(job.companyName ?? "company"),
    location: remote ? "Remote" : locationLabel(job.location),
    remote,
    payLabel: low && high ? `${money(low)} - ${money(high)}` : money(low ?? high),
    payMin: low,
    payMax: high,
    jobTypes: job.type ? [job.type.replaceAll("_", " ")] : [],
    tags: remote ? ["Work from home"] : [],
    easyApply: true,
    postedAt: job.postedAt ? new Date(job.postedAt).toLocaleDateString() : "Recently",
    description: job.description ?? "See the full job description for details.",
    skills: job.jobSkillRequirements?.map(s => ({ name: s.name, required: s.required })) ?? [],
    experience: job.minimumExperienceInMonths ? `${Math.floor(job.minimumExperienceInMonths / 12)} years ${job.minimumExperienceInMonths % 12 > 0 ? `${job.minimumExperienceInMonths % 12} months` : ''}`.trim() : undefined,
    responsibilities: [],
    benefits: [],
  };
}

function toCompany(company: ApiCompany): Company {
  return {
    backendId: company.id,
    slug: slugify(company.name),
    name: company.name,
    industry: company.industry?.name ?? "Company",
    size: "",
    location: locationLabel(company.location),
    rating: 0,
    reviewCount: 0,
    about: company.companyProfileUrl || "Learn more about this company and its open roles.",
    openRoles: 0,
  };
}

export function formatErrorMessage(err: unknown, fallback = "An error occurred"): string {
  if (!err) return fallback;
  const msg = err instanceof Error ? err.message : String(err);
  if (
    msg.toLowerCase().includes("failed to fetch") ||
    msg.toLowerCase().includes("networkerror") ||
    msg.toLowerCase().includes("load failed") ||
    msg.toLowerCase().includes("err_failed")
  ) {
    return "Unable to connect to the server. Please check your connection or ensure the backend server is running.";
  }
  return msg || fallback;
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const isFormData = init?.body instanceof FormData;
  const headers: Record<string, string> = {};
  if (!isFormData) {
    headers["Content-Type"] = "application/json";
  }
  if (init?.headers) {
    Object.assign(headers, init.headers);
  }

  let response: Response;
  try {
    response = await authedFetch(path, { ...init, headers });
  } catch (err) {
    throw new Error(
      "Unable to connect to the server. Please try again later.",
    );
  }

  if (!response.ok) {
    let msg = `Request failed (${response.status})`;
    try {
      const body = await response.text();
      if (body) {
        try {
          // Backend returns JSON like {"timestamp":"...","message":"..."}
          const parsed = JSON.parse(body);
          msg = parsed.message || parsed.error || body;
        } catch {
          msg = body;
        }
      }
    } catch {}
    throw new Error(formatErrorMessage(msg));
  }

  if (response.status === 204) {
    return undefined as T;
  }
  const text = await response.text();
  return text ? (JSON.parse(text) as T) : (undefined as T);
}

export function currentUserId(): number | null {
  const token = accessToken;
  if (!token) return null;
  try {
    const payload = JSON.parse(atob(token.split(".")[1]));
    return typeof payload.userId === "number" ? payload.userId : null;
  } catch {
    return null;
  }
}

export function currentUserRole(): "candidate" | "hiring" | "company" | null {
  const token = accessToken;
  if (!token) return null;
  try {
    const payload = JSON.parse(atob(token.split(".")[1]));
    if (payload.type === "CANDIDATE") return "candidate";
    if (payload.type === "COMPANY") return "company";
    if (payload.type === "HIRING_MANAGER") return "hiring";
    return null;
  } catch {
    return null;
  }
}

export async function authenticate(
  role: "candidate" | "hiring" | "company",
  mode: "signin" | "signup",
  data: Record<string, unknown>,
) {
  const endpoint =
    mode === "signin"
      ? `/login/${role === "hiring" ? "hiring-manager" : role}`
      : `/signup/${role === "hiring" ? "hiring-manager" : role}`;
  const result = await request<{ token: string }>(endpoint, {
    method: "POST",
    body: JSON.stringify(data),
  });
  accessToken = result.token;
  
  try {
    const payload = JSON.parse(atob(result.token.split(".")[1]));
    let derivedRole: "candidate" | "hiring" | "company" | null = null;
    if (payload.type === "CANDIDATE") derivedRole = "candidate";
    else if (payload.type === "COMPANY") derivedRole = "company";
    else if (payload.type === "HIRING_MANAGER") derivedRole = "hiring";
    
    if (derivedRole) {
      localStorage.setItem("hirely-role", derivedRole);
    } else {
      localStorage.setItem("hirely-role", role);
    }
  } catch {
    localStorage.setItem("hirely-role", role);
  }

  if (typeof window !== "undefined") {
    window.dispatchEvent(new Event("hirely-auth-change"));
  }
  return result;
}

// Catalog
export type CatalogItem = { id: number; name: string };
export type CatalogDepartmentItem = { id: number; name: string; companyId: number; companyName: string };
export async function getCatalog() {
  const [skills, roles, industries, companies, departments] = await Promise.all([
    request<CatalogItem[]>("/api/catalog/skills").catch(() => []),
    request<CatalogItem[]>("/api/catalog/roles").catch(() => []),
    request<CatalogItem[]>("/api/catalog/industries").catch(() => []),
    listCompanies().catch(() => []),
    request<CatalogDepartmentItem[]>("/api/catalog/departments").catch(() => []),
  ]);
  return { skills, roles, industries, companies, departments };
}

// Jobs
export async function listJobs(
  query = "",
  filters: {
    location?: string;
    roleId?: number;
    skillIds?: number[];
    companyIds?: number[];
    workMode?: "REMOTE" | "ONSITE" | "HYBRID";
    types?: string[];
    postedAfter?: string;
    salaryGe?: number;
    salaryLe?: number;
  } = {},
) {
  const page = await request<{ content: ApiJobCard[] }>("/api/post-job/filter", {
    method: "POST",
    body: JSON.stringify({
      title: query || null,
      location: filters.location || null,
      sortField: "POSTED_AT",
      sortOrder: "DSC",
      ...filters,
    }),
  });
  return page.content.map(toJob);
}

export async function listJobsPage(
  query = "",
  filters: {
    location?: string;
    roleId?: number;
    skillIds?: number[];
    companyIds?: number[];
    workMode?: "REMOTE" | "ONSITE" | "HYBRID";
    types?: string[];
    postedAfter?: string;
    salaryGe?: number;
    salaryLe?: number;
  } = {},
  page = 0,
  size = 20,
) {
  const res = await request<{ content: ApiJobCard[], totalPages: number, totalElements: number }>(`/api/post-job/filter?page=${page}&size=${size}`, {
    method: "POST",
    body: JSON.stringify({
      title: query || null,
      location: filters.location || null,
      sortField: "POSTED_AT",
      sortOrder: "DSC",
      ...filters,
    }),
  });
  return {
    content: res.content.map(toJob),
    totalPages: res.totalPages,
    totalElements: res.totalElements
  };
}

export async function getJob(id: string) {
  return toJob(await request<ApiJob>(`/api/post-job/${id}`));
}

export async function createJobPosting(data: Record<string, unknown>) {
  return request<ApiJob>("/api/post-job", {
    method: "POST",
    body: JSON.stringify(data),
  });
}

export async function getEmployerJobs() {
  const list = await request<ApiJob[]>("/api/post-job/mine");
  return list.map(toJob);
}

export async function deleteJobPosting(id: string) {
  return request<void>(`/api/post-job/${id}`, { method: "DELETE" });
}

export async function createDepartment(name: string, companyId: number) {
  return request<CatalogDepartmentItem>("/api/departments", {
    method: "POST",
    body: JSON.stringify({ name, companyId }),
  });
}

// Companies
export async function listCompanies() {
  const list = await request<ApiCompany[]>("/api/companies");
  return list.map(toCompany);
}

export async function getCurrentCompany() {
  return request<ApiCompany>("/api/companies/me");
}

export async function updateCompany(data: {
  name?: string;
  companyProfileUrl?: string;
  email?: string;
  location?: { country?: string; state?: string; city?: string };
  departmentId?: number;
  industryId?: number;
}) {
  return request<ApiCompany>("/api/companies/me", {
    method: "PATCH",
    body: JSON.stringify(data),
  });
}

export type HiringManagerMember = {
  id: number;
  firstName: string;
  lastName: string;
  email: string;
  hiringDepartment?: { id: number; name: string };
};

export async function getCompanyHiringManagers() {
  return request<HiringManagerMember[]>("/api/companies/me/hiring-managers");
}

export async function createHiringManager(data: Record<string, unknown>) {
  // Hit signup endpoint but do not save token, since company is calling it
  return request<{ token: string }>("/signup/hiring-manager", {
    method: "POST",
    body: JSON.stringify(data),
  });
}

export async function deleteHiringManager(id: number) {
  return request<void>(`/api/companies/me/hiring-managers/${id}`, { method: "DELETE" });
}

// Hiring Managers
export async function getCurrentHiringManager() {
  return request<HiringManagerMember>("/api/hiring-managers/me");
}

export async function updateHiringManager(
  id: number,
  data: {
    firstName?: string;
    lastName?: string;
    email?: string;
    gender?: string;
    departmentId?: number;
  },
) {
  return request<HiringManagerMember>(`/api/hiring-managers/${id}`, {
    method: "PATCH",
    body: JSON.stringify(data),
  });
}

// Reviews
export type CompanyReview = {
  id: number;
  companyId: number;
  candidateName: string;
  stars: number;
  text: string;
  createdAt: string;
};

export async function getCompanyReviews(companyId: number) {
  return request<CompanyReview[]>(`/api/company-reviews/company/${companyId}`);
}

export async function addCompanyReview(companyId: number, stars: number, text: string) {
  return request<CompanyReview>(`/api/company-reviews?companyId=${companyId}`, {
    method: "POST",
    body: JSON.stringify({ stars, text }),
  });
}

// Candidate Profile & Experience & Skills
export type Candidate = {
  id: number;
  firstName: string;
  lastName: string;
  email: string;
  description?: string;
  location?: { country?: string; state?: string; city?: string };
};

export async function getCurrentCandidate() {
  return request<Candidate>("/api/candidates/me");
}

export async function updateCandidate(data: Partial<Candidate>) {
  return request<Candidate>("/api/candidates/me", {
    method: "PATCH",
    body: JSON.stringify(data),
  });
}

export type CandidateSkill = {
  id: number;
  name: string;
  proficiency: "BEGINNER" | "INTERMEDIATE" | "ADVANCED" | "EXPERT";
};

export async function getCandidateSkills() {
  return request<CandidateSkill[]>("/api/candidate-skills/me");
}

export async function saveCandidateSkills(
  addExistingSkills: { id: number; proficiency: string }[],
  createNewSkills: { name: string; proficiency: string }[],
) {
  return request<void>("/api/candidate-skills/me", {
    method: "POST",
    body: JSON.stringify({ 
      addExistingSkills: addExistingSkills.map(s => ({ id: s.id, proficiency: s.proficiency })), 
      createNewSkills 
    }),
  });
}

export async function deleteCandidateSkill(skillId: number) {
  return request<void>(`/api/candidate-skills/me/${skillId}`, {
    method: "DELETE",
  });
}

export type CandidateExperience = {
  experienceId: number;
  companyName?: string;
  organizationName?: string;
  roleName: string;
  description?: string;
  fromDate?: string;
  toDate?: string;
};

export async function getCandidateExperiences() {
  return request<CandidateExperience[]>("/api/candidate-experiences/me");
}

export async function addCandidateExperience(exp: {
  organizationName: string;
  roleName: string;
  description?: string;
  fromDate: string;
  toDate?: string;
}) {
  return request<void>("/api/candidate-experiences/me", {
    method: "POST",
    body: JSON.stringify({
      existingRoles: [],
      createRoles: [
        {
          organizationName: exp.organizationName,
          roleName: exp.roleName,
          description: exp.description || "",
          fromDate: exp.fromDate ? `${exp.fromDate}T00:00:00` : new Date().toISOString(),
          toDate: exp.toDate ? `${exp.toDate}T00:00:00` : null,
        },
      ],
    }),
  });
}

export async function deleteCandidateExperience(id: number) {
  return request<void>(`/api/candidate-experiences/me/${id}`, {
    method: "DELETE",
  });
}

// Resumes
export type Resume = {
  id: number;
  fileName: string;
  uploadedAt: string;
  extractedText?: string;
};

export async function getResumes() {
  return request<Resume[]>("/api/files/upload/resume");
}

export async function uploadResume(file: File) {
  const formData = new FormData();
  formData.append("file", file);
  return request<Resume>("/api/files/upload/resume", {
    method: "POST",
    body: formData,
  });
}

export async function deleteResume(id: number) {
  return request<void>(`/api/files/upload/resume/${id}`, {
    method: "DELETE",
  });
}

export async function fetchResumeBlobUrl(id: number) {
  const response = await authedFetch(`/api/files/upload/resume/${id}/download`);
  if (!response.ok) {
    throw new Error("Failed to download resume");
  }
  const blob = await response.blob();
  return window.URL.createObjectURL(blob);
}

// Applications & Applicants
export async function applyToJob(jobId: string, candidateId: number, coverLetter?: string, resumeId?: number, alerts?: boolean) {
  return request<void>(
    `/api/apply?jobId=${encodeURIComponent(jobId)}&candidateId=${candidateId}${
      coverLetter ? `&coverLetter=${encodeURIComponent(coverLetter)}` : ""
    }${resumeId ? `&resumeId=${resumeId}` : ""}${alerts ? `&alerts=true` : ""}`,
    { method: "POST" },
  );
}

export type UserApplication = {
  id: number;
  jobId: number;
  jobTitle: string;
  companyName: string;
  appliedAt: string;
  status: "APPLIED" | "SCREENING" | "INTERVIEW" | "OFFER" | "REJECTED";
};

export async function getMyApplications() {
  return request<UserApplication[]>("/api/applications/me");
}

export type JobApplicant = {
  applicationId: number;
  candidateId: number;
  firstName: string;
  lastName: string;
  email: string;
  description?: string;
  location?: { country?: string; state?: string; city?: string };
  appliedAt: string;
  status: "APPLIED" | "SCREENING" | "INTERVIEW" | "OFFER" | "REJECTED";
  skills: CandidateSkill[];
  experiences: CandidateExperience[];
  coverLetter?: string;
  resumeId?: number;
  resumeName?: string;
};

export async function getJobApplicants(jobId: string) {
  return request<JobApplicant[]>(`/api/applications/job/${jobId}`);
}

export async function updateApplicationStatus(
  applicationId: number,
  status: "APPLIED" | "SCREENING" | "INTERVIEW" | "OFFER" | "REJECTED",
) {
  return request<UserApplication>(`/api/applications/${applicationId}`, {
    method: "PATCH",
    body: JSON.stringify({ status }),
  });
}

export async function deleteJobApplication(applicationId: number) {
  return request<void>(`/api/apply/${applicationId}`, {
    method: "DELETE",
  });
}

export interface DetailedApplication {
  id: number;
  status: string;
  appliedAt: string;
  coverLetter: string | null;
  resumeId: number | null;

  jobId: number;
  jobTitle: string;
  jobDescription: string;
  jobLocation: Location;
  jobWorkMode: string;
  jobSalaryLower: number;
  jobSalaryHigher: number;
  companyId: number;
  companyName: string;
  totalApplicants: number;
}

export async function getApplicationDetails(applicationId: number) {
  return request<DetailedApplication>(`/api/apply/${applicationId}`);
}

export async function downloadApplicationResumeBlob(applicationId: number): Promise<Blob> {
  const response = await authedFetch(`/api/applications/${applicationId}/resume/download`);
  if (!response.ok) {
    throw new Error("Failed to download resume");
  }
  return response.blob();
}

// End of api functions

// Notifications
export type AppNotificationResponse = {
  id: number;
  title: string;
  message: string;
  createdAt: string;
};

export async function getNotifications() {
  return request<AppNotificationResponse[]>("/api/notifications/me");
}
