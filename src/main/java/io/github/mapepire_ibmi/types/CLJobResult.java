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
     * The job number, parsed from {@link #job} when non-empty.
     */
    @JsonIgnore
    private String number;

    /**
     * The job user, parsed from {@link #job} when non-empty.
     */
    @JsonIgnore
    private String user;

    /**
     * The job name, parsed from {@link #job} when non-empty.
     */
    @JsonIgnore
    private String name;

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
     * Get the parsed job number.
     *
     * @return The job number, or {@code null} if not parsed.
     */
    public String getNumber() {
        return number;
    }

    /**
     * Set the parsed job number.
     *
     * @param number The job number (including leading zeros when present in {@link #job}).
     */
    public void setNumber(String number) {
        this.number = number;
    }

    /**
     * Get the parsed job user.
     *
     * @return The job user, or {@code null} if not parsed.
     */
    public String getUser() {
        return user;
    }

    /**
     * Set the parsed job user.
     *
     * @param user The job user.
     */
    public void setUser(String user) {
        this.user = user;
    }

    /**
     * Get the parsed job name.
     *
     * @return The job name, or {@code null} if not parsed.
     */
    public String getName() {
        return name;
    }

    /**
     * Set the parsed job name.
     *
     * @param name The job name.
     */
    public void setName(String name) {
        this.name = name;
    }
}
