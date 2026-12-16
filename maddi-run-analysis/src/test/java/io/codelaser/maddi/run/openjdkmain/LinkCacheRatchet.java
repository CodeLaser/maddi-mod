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

package io.codelaser.maddi.run.openjdkmain;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;

import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;

import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;
import io.codelaser.maddi.modification.analyzer.impl.LinkCacheStatistics;

/**
 * A floor under the link cache's hit rate on a corpus (#76). A broken cache changes no verdict, only the running time,
 * which nothing checks: from 2026-12-11 to 12-16 langchain4j had 3% hits instead of 82%, and took 334 s instead of
 * 98 s. The floors are well below the measured rates, as the rate moves a little with the schedule of a parallel run.
 * <p>
 * A run that goes through Main leaves no analyzer to ask: the statistics are the argument of its log line.
 */
final class LinkCacheRatchet extends AppenderBase<ILoggingEvent> implements AutoCloseable {
    private final Logger logger = (Logger) LoggerFactory.getLogger(IteratingAnalyzerImpl.class);
    private final Level levelBefore = logger.getLevel();
    private volatile LinkCacheStatistics last;

    LinkCacheRatchet() {
        setContext(logger.getLoggerContext());
        start();
        logger.setLevel(Level.INFO);
        logger.addAppender(this);
    }

    @Override
    protected void append(ILoggingEvent event) {
        if (event.getArgumentArray() == null) return;
        Arrays.stream(event.getArgumentArray()).filter(LinkCacheStatistics.class::isInstance)
                .forEach(a -> last = (LinkCacheStatistics) a);
    }

    void check(double floor) {
        assertNotNull(last, "no link cache statistics were logged");
        check(last, floor);
    }

    static void check(LinkCacheStatistics statistics, double floor) {
        if (System.getenv("NOLINKCACHE") != null) return;
        assertTrue(statistics.hitRate() >= floor, "link cache: fewer than " + Math.round(100 * floor)
                                                  + "% of the lookups are hits: " + statistics);
    }

    @Override
    public void close() {
        logger.detachAppender(this);
        logger.setLevel(levelBefore);
        stop();
    }
}
