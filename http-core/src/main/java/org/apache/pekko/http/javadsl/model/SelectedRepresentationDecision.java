/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.http.javadsl.model;

import org.apache.pekko.annotation.ApiMayChange;

/**
 * What to do with a request according to its preconditions, see {@link
 * SelectedRepresentationConditions}.
 *
 * @since 2.1.0
 */
@ApiMayChange
public enum SelectedRepresentationDecision {
  /** Handle the request as usual, including a {@code Range} header. */
  PROCEED,

  /**
   * Handle the request as if it had no {@code Range} header, because its {@code If-Range} does not
   * match or cannot be compared without the validator.
   */
  IGNORE_RANGE,

  /** Respond with {@code 304 Not Modified}. */
  NOT_MODIFIED,

  /** Respond with {@code 412 Precondition Failed}. */
  PRECONDITION_FAILED
}
