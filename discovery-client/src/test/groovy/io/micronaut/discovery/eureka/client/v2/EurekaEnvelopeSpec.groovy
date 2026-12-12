/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.discovery.eureka.client.v2

import io.micronaut.http.client.exceptions.HttpClientException
import spock.lang.Specification

class EurekaEnvelopeSpec extends Specification {

    void "the applications envelope returns its applications"() {
        given:
        def application = new ApplicationInfo("foo", [])

        expect:
        new AbstractEurekaClient.ApplicationInfos([application]).applicationList() == [application]
        new AbstractEurekaClient.ApplicationInfos((List<ApplicationInfo>) null).applicationList() == []
    }

    void "the applications envelope requires the applications member"() {
        when:
        new AbstractEurekaClient.ApplicationInfos((AbstractEurekaClient.Applications) null).applicationList()

        then:
        HttpClientException e = thrown()
        e.message == 'The Eureka response has no applications member'
    }

    void "the application envelope requires the application member"() {
        given:
        def application = new ApplicationInfo("foo", [])

        expect:
        new AbstractEurekaClient.ApplicationInfoWrapper(application).requiredApplication().is(application)

        when:
        new AbstractEurekaClient.ApplicationInfoWrapper(null).requiredApplication()

        then:
        HttpClientException e = thrown()
        e.message == 'The Eureka response has no application member'
    }

    void "the instance envelope requires the instance member"() {
        given:
        def instance = new InstanceInfo("localhost", "foo")

        expect:
        new AbstractEurekaClient.InstanceInfoWrapper(instance).requiredInstance().is(instance)

        when:
        new AbstractEurekaClient.InstanceInfoWrapper(null).requiredInstance()

        then:
        HttpClientException e = thrown()
        e.message == 'The Eureka response has no instance member'
    }
}
