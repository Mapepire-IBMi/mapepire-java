package io.github.mapepire_ibmi.types;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Represents the result of a CL command definition XML request.
 */
public class GetCmdXmlResult extends ServerResponse {
    /**
     * The extended command definition XML from QCDRCMDD CMDD0200.
     */
    @JsonProperty("xml")
    private String xml;

    /**
     * Construct a new GetCmdXmlResult instance.
     */
    public GetCmdXmlResult() {
        super();
    }

    /**
     * Construct a new GetCmdXmlResult instance.
     *
     * @param id            The unique identifier for the request.
     * @param success       Whether the request was successful.
     * @param error         The error message, if any.
     * @param sqlRc         The SQL return code.
     * @param sqlState      The SQL state code.
     * @param executionTime The execution time in milliseconds.
     * @param xml           The extended command definition XML.
     */
    public GetCmdXmlResult(String id, boolean success, String error, int sqlRc, String sqlState,
            long executionTime, String xml) {
        super(id, success, error, sqlRc, sqlState, executionTime);
        this.xml = xml;
    }

    /**
     * Get the extended command definition XML.
     *
     * @return The extended command definition XML.
     */
    public String getXml() {
        return xml;
    }

    /**
     * Set the extended command definition XML.
     *
     * @param xml The extended command definition XML.
     */
    public void setXml(String xml) {
        this.xml = xml;
    }
}
