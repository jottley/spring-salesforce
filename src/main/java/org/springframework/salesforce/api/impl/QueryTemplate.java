/**
 * Copyright (C) 2017-2026 https://github.com/jottley/spring-salesforce
 *
 * <p>Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file
 * except in compliance with the License. You may obtain a copy of the License at
 *
 * <p>http://www.apache.org/licenses/LICENSE-2.0
 *
 * <p>Unless required by applicable law or agreed to in writing, software distributed under the
 * License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either
 * express or implied. See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.springframework.salesforce.api.impl;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.salesforce.api.QueryOperations;
import org.springframework.salesforce.api.QueryResult;
import org.springframework.salesforce.api.ResultItem;
import org.springframework.salesforce.api.Salesforce;
import org.springframework.web.client.RestTemplate;

/**
 * Default implementation of {@link QueryOperations} for SOQL queries.
 *
 * <p>Methods that accept a batch size use this parameter to control the number of records returned
 * per page. batchSize is a numeric value that specifies the number of records returned for a query
 * request. Child objects count toward the number of records for the batch size. For example, in
 * relationship queries, multiple child objects are returned per parent row returned.
 *
 * <p>The default is 2,000; the minimum is 200, and the maximum is 2,000. There is no guarantee that
 * the requested batch size is the actual batch size. Salesforce makes changes as necessary to
 * maximize performance.
 *
 * @author Umut Utkan
 * @author Jared Ottley
 */
public class QueryTemplate extends AbstractSalesForceOperations<Salesforce>
    implements QueryOperations {

  /** The header used to specify query options for Salesforce requests. */
  /**
   * The only path accepted as a {@code nextRecordsUrl}: a query or queryAll locator under the data
   * services. The host is never taken from the caller, and this also stops the caller reaching any
   * other path on the instance, for example with {@code ..} (Salesforce resolves dot segments).
   */
  private static final Pattern NEXT_RECORDS_PATH =
      Pattern.compile("/services/data/v\\d{1,3}\\.\\d/(?:query|queryAll)/[A-Za-z0-9_-]+");

  private static final String SFORCE_QUERY_OPTIONS_HEADER = "Sforce-Query-Options";

  /** The query options for batch size. */
  private static final String QUERY_OPTIONS_BATCH_SIZE = "batchSize=";

  /** The shared rest template used for requests. */
  private final RestTemplate restTemplate;

  /**
   * Creates the operations instance.
   *
   * @param api the {@link Salesforce} instance this operations object belongs to
   * @param restTemplate the shared rest template used for requests
   */
  public QueryTemplate(Salesforce api, RestTemplate restTemplate) {
    super(api);
    this.restTemplate = restTemplate;
  }

  /**
   * Runs a SOQL query, excluding deleted and archived records.
   *
   * @param query the SOQL query
   * @return the first page of results
   */
  @Override
  public QueryResult query(String query) {
    return query(query, false);
  }

  /**
   * Runs a SOQL query with the specified batch size, excluding deleted and archived records.
   *
   * @param query the SOQL query
   * @param batchSize the number of records to return per page, from 200 to 2000; Salesforce may
   *     adjust it
   * @return the first page of results
   * @throws IllegalArgumentException if the batch size is not between 200 and 2000
   */
  @Override
  public QueryResult query(String query, int batchSize) {
    return query(query, false, batchSize);
  }

  /**
   * Runs a SOQL query, optionally including deleted and archived records.
   *
   * @param query the SOQL query
   * @param includeDeletedItems {@code true} to use the {@code queryAll} resource
   * @return the first page of results
   */
  @Override
  public QueryResult query(String query, boolean includeDeletedItems) {
    // No batch size: send no header, so Salesforce picks the size.
    return executeQuery(query, includeDeletedItems, new HttpHeaders());
  }

  /**
   * Runs a SOQL query, optionally including deleted and archived records.
   *
   * @param query the SOQL query
   * @param includeDeletedItems {@code true} to use the {@code queryAll} resource
   * @param batchSize the number of records to return per page, from 200 to 2000; Salesforce may
   *     adjust it
   * @return the first page of results
   * @throws IllegalArgumentException if the batch size is not between 200 and 2000
   */
  @Override
  public QueryResult query(String query, boolean includeDeletedItems, int batchSize) {
    // Validates every value, so no int, -1 included, is treated as "no batch size".
    return executeQuery(query, includeDeletedItems, queryOptionsHeaders(batchSize));
  }

  /**
   * Sends the query request.
   *
   * @param query the SOQL query
   * @param includeDeletedItems {@code true} to use the {@code queryAll} resource
   * @param headers the headers to send; empty when no query options are set
   * @return the first page of results
   */
  private QueryResult executeQuery(String query, boolean includeDeletedItems, HttpHeaders headers) {
    String queryType = includeDeletedItems ? "/queryAll" : "/query";
    requireAuthorization();
    URI uri = queryUri(api.getBaseUrl() + "/" + getVersion() + queryType, "q", query);

    ResponseEntity<QueryResult> response =
        restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(headers), QueryResult.class);
    return response.getBody();
  }

  /**
   * Fetches the next page of a query result.
   *
   * <p>A value containing {@code /} is treated as a path (the {@code nextRecordsUrl}) on the same
   * host as the API base URL; anything else is treated as a query locator. No batch size is sent
   * with this request, so Salesforce's default applies to the page. Use {@link #nextPage(String,
   * int)} to set the batch size.
   *
   * @param pathOrToken the {@code nextRecordsUrl} or the query locator
   * @return the next page of results
   * @throws IllegalArgumentException if the value is null, blank, {@code .} or {@code ..}, or is a
   *     path that is not a {@code /services/data/vNN.N/query/<locator>} (or {@code queryAll}) path
   */
  @Override
  public QueryResult nextPage(String pathOrToken) {
    return fetchPage(pathOrToken, new HttpHeaders());
  }

  /**
   * Fetches the next page of a query result with the specified batch size.
   *
   * @param pathOrToken the {@code nextRecordsUrl} or the query locator
   * @param batchSize the number of records to return per page, from 200 to 2000; Salesforce may
   *     adjust it
   * @return the next page of results
   * @throws IllegalArgumentException if the value is null, blank, {@code .} or {@code ..}, is a
   *     path that is not a {@code /services/data/vNN.N/query/<locator>} (or {@code queryAll}) path,
   *     or the batch size is not between 200 and 2000
   */
  @Override
  public QueryResult nextPage(String pathOrToken, int batchSize) {
    return fetchPage(pathOrToken, queryOptionsHeaders(batchSize));
  }

  /**
   * Sends the request for a page of an existing query.
   *
   * @param pathOrToken the {@code nextRecordsUrl} or the query locator
   * @param headers the headers to send; empty when no query options are set
   * @return the page
   * @throws IllegalArgumentException if the value is null, blank, {@code .} or {@code ..}, or is a
   *     path that is not a query or queryAll locator path
   */
  private QueryResult fetchPage(String pathOrToken, HttpHeaders headers) {
    requireAuthorization();
    requirePathSegment("query locator", pathOrToken);
    HttpEntity<Void> entity = new HttpEntity<>(headers);
    if (pathOrToken.contains("/")) {
      // Take the host from getBaseUrl() so it matches the one the first page was fetched from.
      // getInstanceUrl() can be null (the template then falls back to its default host), which
      // would produce a "null/services/..." URL.
      // The path is appended to the scheme and authority as text rather than resolved as a URI:
      // resolving would let a value such as "//other.host/x" replace the host, and this request
      // carries the bearer token.
      URI base = URI.create(api.getBaseUrl());
      String path = pathOrToken.startsWith("/") ? pathOrToken : "/" + pathOrToken;
      if (!NEXT_RECORDS_PATH.matcher(path).matches()) {
        throw new IllegalArgumentException(
            "Invalid query locator: a path must look like"
                + " /services/data/v68.0/query/<locator> (or queryAll)");
      }
      return restTemplate
          .exchange(
              base.getScheme() + "://" + base.getRawAuthority() + path,
              HttpMethod.GET,
              entity,
              QueryResult.class)
          .getBody();
    } else {
      return restTemplate
          .exchange(
              api.getBaseUrl() + "/" + getVersion() + "/query/{token}",
              HttpMethod.GET,
              entity,
              QueryResult.class,
              pathOrToken)
          .getBody();
    }
  }

  /**
   * Pages through the result set and aggregates all sObjects into a single result set, including
   * deleted and archived records (it uses the {@code queryAll} resource). USUAL WARNINGS ABOUT
   * RESULT SET SIZE APPLY.
   *
   * @param query the SOQL query
   * @return a result containing the records from every page
   */
  @Override
  public QueryResult queryAll(String query) {
    return queryAll(query, true);
  }

  /**
   * Pages through the result set and aggregates all sObjects into a single result set, optionally
   * including deleted and archived records. USUAL WARNINGS ABOUT RESULT SET SIZE APPLY.
   *
   * <p>Later pages are fetched from the {@code nextRecordsUrl} that Salesforce returns with each
   * page. This method takes no batch size and sends none, so Salesforce's default applies to every
   * page. To set a batch size on the {@code queryAll} resource, use {@link #query(String, boolean,
   * int)}.
   *
   * @param query the SOQL query
   * @param includeDeletedItems {@code true} to use the {@code queryAll} resource, {@code false} to
   *     use {@code query} and exclude deleted and archived records
   * @return a result containing the records from every page
   */
  @Override
  public QueryResult queryAll(String query, boolean includeDeletedItems) {

    QueryResult page = query(query, includeDeletedItems);
    // set up the final result set. (mostly to get the done flag set properly)
    QueryResult results = new QueryResult(page.getTotalSize(), true);
    // A new list, so appending later pages never changes the first page's own list
    List<ResultItem> records = new ArrayList<>();
    if (page.getRecords() != null) {
      records.addAll(page.getRecords());
    }
    results.setRecords(records);

    while (StringUtils.isNotBlank(page.getNextRecordsUrl())) {
      page = nextPage(page.getNextRecordsUrl());
      if (page.getRecords() != null) {
        records.addAll(page.getRecords());
      }
    }
    return results;
  }

  /**
   * Builds the HTTP header for a query request with the specified batch size.
   *
   * @param batchSize the number of records to return per page, must be between 200 and 2000
   * @return the HTTP headers containing the query options
   * @throws IllegalArgumentException if the batch size is not within the valid range
   */
  private HttpHeaders queryOptionsHeaders(int batchSize) {
    if (batchSize < 200 || batchSize > 2000) {
      throw new IllegalArgumentException("Batch size must be between 200 and 2000");
    }

    HttpHeaders headers = new HttpHeaders();
    headers.add(SFORCE_QUERY_OPTIONS_HEADER, QUERY_OPTIONS_BATCH_SIZE + batchSize);
    return headers;
  }
}
