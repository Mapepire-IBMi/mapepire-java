package io.github.mapepire_ibmi.types;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Represents the result of a remote command job identifier request.
 */
public class CLJobResult extends ServerResponse {
    /**
     * The remote command job identifier in {@code number/user/name} form, or an
     * empty string if no remote command job is available yet.
     */
    @JsonProperty("job")
    private String job;

    /**
     * Construct a new CLJobResult instance.
     */
    public CLJobResult() {
        super();
    }

    /**
     * Construct a new CLJobResult instance.
     *
     * @param id            The unique identifier for the request.
     * @param success       Whether the request was successful.
     * @param error         The error message, if any.
     * @param sqlRc         The SQL return code.
     * @param sqlState      The SQL state code.
     * @param executionTime The execution time in milliseconds.
     * @param job           The remote command job identifier.
     */
    public CLJobResult(String id, boolean success, String error, int sqlRc, String sqlState,
            long executionTime, String job) {
        super(id, success, error, sqlRc, sqlState, executionTime);
        this.job = job;
    }

    /**
     * Get the remote command job identifier.
     *
     * @return The job identifier in {@code number/user/name} form, or an empty
     *         string if unavailable.
     */
    public String getJob() {
        return job;
    }

    /**
     * Set the remote command job identifier.
     *
     * @param job The job identifier in {@code number/user/name} form.
     */
    public void setJob(String job) {
        this.job = job;
    }

    /**
     * Get the job number parsed from {@link #job}.
     *
     * @return The job number, including leading zeros, or {@code null} if
     *         {@link #job} cannot be parsed.
     */
    @JsonIgnore
    public String getNumber() {
        return jobPart(0);
    }

    /**
     * Get the job user parsed from {@link #job}.
     *
     * @return The job user, or {@code null} if {@link #job} cannot be parsed.
     */
    @JsonIgnore
    public String getUser() {
        return jobPart(1);
    }

    /**
     * Get the job name parsed from {@link #job}.
     *
     * @return The job name, or {@code null} if {@link #job} cannot be parsed.
     */
    @JsonIgnore
    public String getName() {
        return jobPart(2);
    }

    /**
     * Return one {@code number/user/name} part from {@link #job}.
     *
     * @param index The part index, 0 for number, 1 for user, 2 for name.
     * @return The requested part, or {@code null} if {@link #job} cannot be parsed.
     */
    private String jobPart(int index) {
        if (job == null || job.isEmpty()) {
            return null;
        }

        String[] parts = job.split("/", 3);
        if (parts.length != 3) {
            return null;
        }
        return parts[index];
    }
}
