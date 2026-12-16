/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2019-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.http.scaladsl.server
package directives

import org.apache.pekko
import pekko.http.scaladsl.model.FormData
import pekko.http.scaladsl.server.RoutingSpec

class CompatFormFieldSpec extends RoutingSpec {
  "FormFieldDirectives" should {
    "extract a value with a directive compiled against the compatibility baseline" in {
      Post("/", FormData("num" -> "12")) ~> CompatFormField.oneParameter(echoComplete) ~> check {
        responseAs[String] shouldEqual "12"
      }
    }

    "run a complete route compiled against the compatibility baseline" in {
      Post("/", FormData("num" -> "12")) ~> CompatFormField.oneParameterRoute ~> check {
        responseAs[String] shouldEqual "12"
      }
    }
  }
}
