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

package org.apache.pekko.http.javadsl.model.headers;

import java.util.Optional;
import org.apache.pekko.annotation.DoNotInherit;
import org.apache.pekko.http.javadsl.model.DateTime;
import org.apache.pekko.http.scaladsl.model.headers.If$minusRange$;

/**
 * Model for the `If-Range` header. Specification: <a
 * href="https://www.rfc-editor.org/rfc/rfc9110.html#section-13.1.5">RFC 9110, Section 13.1.5</a>.
 *
 * <p>The header carries either an entity tag or a date, so exactly one of {@link #getEntityTag()}
 * and {@link #getDateTime()} is defined.
 *
 * @since 2.1.0
 */
@DoNotInherit
public abstract class IfRange extends org.apache.pekko.http.scaladsl.model.HttpHeader {
  /** Returns the entity tag, if the header carries an entity tag. */
  public abstract Optional<EntityTag> getEntityTag();

  /** Returns the date, if the header carries a date. */
  public abstract Optional<DateTime> getDateTime();

  public static IfRange create(EntityTag entityTag) {
    return If$minusRange$.MODULE$.apply(
        (org.apache.pekko.http.scaladsl.model.headers.EntityTag) entityTag);
  }

  public static IfRange create(DateTime dateTime) {
    return If$minusRange$.MODULE$.apply((org.apache.pekko.http.scaladsl.model.DateTime) dateTime);
  }
}
