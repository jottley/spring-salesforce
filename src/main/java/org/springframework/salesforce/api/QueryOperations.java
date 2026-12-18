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
package org.springframework.salesforce.api;

/**
 * Defines operations for executing SOQL queries.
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
public interface QueryOperations {

  /**
   * Execute SOQL query and return the first page of results, excluding deleted and archived
   * records. No batch size is sent, so Salesforce's default applies.
   *
   * @param query The SOQL query to execute
   * @return QueryResult
   */
  QueryResult query(String query);

  /**
   * Execute SOQL query with the given batch size and return the first page of results, excluding
   * deleted and archived records.
   *
   * @param query The SOQL query to execute
   * @param batchSize The number of records to return per page, from 200 to 2000; Salesforce may
   *     adjust it
   * @return QueryResult
   * @throws IllegalArgumentException if the batch size is not between 200 and 2000
   */
  QueryResult query(String query, int batchSize);

  /**
   * Execute SOQL query and return the first page of results, optionally including deleted and
   * archived records. No batch size is sent, so Salesforce's default applies.
   *
   * @param query The SOQL query to execute
   * @param includeDeletedItems {@code true} to also return deleted and archived records, by using
   *     the {@code queryAll} resource instead of {@code query}
   * @return QueryResult
   * @see <a
   *     href="https://developer.salesforce.com/docs/atlas.en-us.api_rest.meta/api_rest/dome_queryall.htm">QueryAll</a>
   */
  QueryResult query(String query, boolean includeDeletedItems);

  /**
   * Execute SOQL query with the given batch size and return the first page of results, optionally
   * including deleted and archived records.
   *
   * @param query The SOQL query to execute
   * @param includeDeletedItems {@code true} to also return deleted and archived records, by using
   *     the {@code queryAll} resource instead of {@code query}
   * @param batchSize The number of records to return per page, from 200 to 2000; Salesforce may
   *     adjust it
   * @return QueryResult
   * @throws IllegalArgumentException if the batch size is not between 200 and 2000
   * @see <a
   *     href="https://developer.salesforce.com/docs/atlas.en-us.api_rest.meta/api_rest/dome_queryall.htm">QueryAll</a>
   */
  QueryResult query(String query, boolean includeDeletedItems, int batchSize);

  /**
   * Retrieves the next page of a query result.
   *
   * <p>The argument is usually the {@code nextRecordsUrl} of the previous {@link QueryResult}, a
   * path such as {@code /services/data/v68.0/query/01gxx-2000}, or just the query locator token. A
   * path is always sent to the same host as the first page, never to a host named in the argument.
   * No batch size is sent with this request, so Salesforce's default applies to this page. To keep
   * the batch size the query asked for, use {@link #nextPage(String, int)}.
   *
   * @param urlOrToken the {@code nextRecordsUrl} path or the query locator token
   * @return the next page of results
   * @throws IllegalArgumentException if the value is null, blank, {@code .} or {@code ..}
   */
  QueryResult nextPage(String urlOrToken);

  /**
   * Retrieves the next page of a query result, asking for the given batch size. Salesforce does not
   * carry the batch size of the first request over to later pages, so pass the same size the query
   * used to keep pages the same size. As always, Salesforce may adjust it.
   *
   * <p>The first argument is as for {@link #nextPage(String)}.
   *
   * @param urlOrToken the {@code nextRecordsUrl} path or the query locator token
   * @param batchSize the number of records to return per page, from 200 to 2000; Salesforce may
   *     adjust it
   * @return the next page of results
   * @throws IllegalArgumentException if the value is null, blank, {@code .} or {@code ..}, or the
   *     batch size is not between 200 and 2000
   */
  QueryResult nextPage(String urlOrToken, int batchSize);

  /**
   * Executes the SOQL query and follows {@code nextRecordsUrl} until every page has been read,
   * returning all records in one result. Deleted and archived records are included: it uses the
   * {@code queryAll} resource. To exclude them, use {@link #queryAll(String, boolean)} with {@code
   * false}. The whole result set is held in memory, so large result sets are costly. This method
   * takes no batch size, so Salesforce's default applies to every page. The Salesforce {@code
   * queryAll} resource itself does accept one: to set it, use {@link #query(String, boolean, int)}
   * with {@code true}.
   *
   * @param query The SOQL query to execute
   * @return QueryResult
   */
  QueryResult queryAll(String query);

  /**
   * Executes the SOQL query and follows {@code nextRecordsUrl} until every page has been read,
   * returning all records in one result, optionally including deleted and archived records. {@code
   * queryAll(query, true)} is the same as {@link #queryAll(String)}; {@code queryAll(query, false)}
   * uses the {@code query} resource and excludes deleted and archived records. The whole result set
   * is held in memory, so large result sets are costly. This method takes no batch size, so
   * Salesforce's default applies to every page. The Salesforce {@code queryAll} resource itself
   * does accept one: to set it, use {@link #query(String, boolean, int)} with {@code true}.
   *
   * @param query The SOQL query to execute
   * @param includeDeletedItems {@code true} to include deleted and archived records
   * @return QueryResult
   */
  QueryResult queryAll(String query, boolean includeDeletedItems);
}
