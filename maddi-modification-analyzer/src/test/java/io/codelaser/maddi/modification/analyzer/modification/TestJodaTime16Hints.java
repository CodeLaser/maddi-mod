/*
 * maddi: a modification analyzer for duplication detection and immutability.
 * Copyright 2020-2026, CodeLaser BV, https://github.com/CodeLaser/maddi
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.codelaser.maddi.modification.analyzer.modification;

/**
 * TestJodaTimeHints on joda-time 1.6: the libs/jodatime hints are composed from 2.15.0 and serve 1.6 by matching
 * class name and method signature (JODATIME.md, "How the two versions share one set of hints"). Same input, same
 * expected verdicts. Runs in the task testJodaTime16, whose class path has joda-time 1.6 in place of 2.15.0.
 */
public class TestJodaTime16Hints extends TestJodaTimeHints {
}
