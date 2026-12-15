/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2009-2022 Lightbend Inc. <https://www.lightbend.com>
 */

package docs.http.scaladsl

import org.apache.pekko
import pekko.testkit.PekkoSpec

class UnmarshalSpec extends PekkoSpec {

  "use unmarshal" in {
    // #use-unmarshal
    import org.apache.pekko.http.scaladsl.unmarshalling.Unmarshal
    import system.dispatcher // Optional ExecutionContext (default from Materializer)

    import scala.concurrent.Await
    import scala.concurrent.duration._

    val intFuture = Unmarshal("42").to[Int]
    val int = Await.result(intFuture, 1.second) // don't block in non-test code!
    int shouldEqual 42

    val boolFuture = Unmarshal("off").to[Boolean]
    val bool = Await.result(boolFuture, 1.second) // don't block in non-test code!
    bool shouldBe false
    // #use-unmarshal
  }

  "use unmarshal without execution context" in {
    import pekko.http.scaladsl.unmarshalling.Unmarshal

    import scala.concurrent.Await
    import scala.concurrent.duration._

    val intFuture = Unmarshal("42").to[Int]
    val int = Await.result(intFuture, 1.second) // don't block in non-test code!
    int shouldEqual 42

    val boolFuture = Unmarshal("off").to[Boolean]
    val bool = Await.result(boolFuture, 1.second) // don't block in non-test code!
    bool shouldBe false
  }

  "use a Java record with Jackson from Scala" in {
    import com.google.gson.JsonParser
    import org.apache.pekko.http.javadsl.server.examples.petstore.Pet

    import scala.concurrent.duration._

    // #scala-jackson
    import org.apache.pekko.http.javadsl.marshallers.jackson.Jackson
    import org.apache.pekko.http.javadsl.marshalling.Marshaller
    import org.apache.pekko.http.scaladsl.marshalling.{ Marshal, ToEntityMarshaller }
    import org.apache.pekko.http.scaladsl.model.{ ContentTypes, HttpEntity, RequestEntity }
    import org.apache.pekko.http.scaladsl.unmarshalling.{ FromEntityUnmarshaller, Unmarshal }
    import system.dispatcher

    implicit val writePet: ToEntityMarshaller[Pet] =
      Marshaller.asScalaEntityMarshaller(Jackson.marshaller[Pet]())
    implicit val readPet: FromEntityUnmarshaller[Pet] =
      Jackson.unmarshaller(classOf[Pet]).asScala

    val written = Marshal(new Pet(7, "Milo")).to[RequestEntity]
    val input = HttpEntity(ContentTypes.`application/json`, """{"id":8,"name":"Luna"}""")
    val read = Unmarshal(input).to[Pet]
    // #scala-jackson

    val entity = written.futureValue.toStrict(3.seconds).futureValue
    entity.contentType shouldEqual ContentTypes.`application/json`
    JsonParser.parseString(entity.data.utf8String) shouldEqual JsonParser.parseString("""{"id":7,"name":"Milo"}""")
    read.futureValue shouldEqual new Pet(8, "Luna")
  }
}
