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

package io.codelaser.maddi.modification.analyzer.field;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.intellij.lang.annotations.Language;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.info.Info;
import io.codelaser.maddi.cst.api.info.TypeInfo;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl;
import io.codelaser.maddi.modification.analyzer.CommonTest;
import io.codelaser.maddi.modification.analyzer.impl.IteratingAnalyzerImpl;

/**
 * CodeLaser/maddi-mod#260. 'running.add(interest.add(fees))': each call of Money.add creates an object, and both had the
 * name of the one 'new' in Money.add. The sum then had the currency of 'interest' as well, so 'dto.loan.currency' was
 * linked to the installments, and the change of an installment's Date reached it.
 */
public class TestModificationThroughAdd extends CommonTest {

    @Language("java")
    private static final String INPUT = """
            package a.b;
            import java.math.BigDecimal;
            import java.util.Date;
            import java.util.List;
            class X {
                static class Cur {
                    private final Short id;
                    Cur(Short id) { this.id = id; }
                    Short getId() { return id; }
                }
                static final class Money {
                    private final Cur currency;
                    private final BigDecimal amount;
                    Money(Cur currency, BigDecimal amount) { this.currency = currency; this.amount = amount; }
                    Cur getCurrency() { return currency; }
                    Money add(Money money) { return new Money(currency, amount.add(money.amount)); }
                }
                static class Installment {
                    private Date due;
                    private Money fees;
                    private Money interest;
                    Date getDue() { return due; }
                    Money getFees() { return fees; }
                    Money getInterest() { return interest; }
                }
                static class Dto {
                    private final Money loan;
                    private final List<Installment> installments;
                    Dto(Money loan, List<Installment> installments) { this.loan = loan; this.installments = installments; }
                    Money getLoan() { return loan; }
                    List<Installment> getInstallments() { return installments; }
                }
                static Money total(Dto dto) {
                    Money running = new Money(dto.getLoan().getCurrency(), BigDecimal.ZERO);
                    Installment installment = dto.getInstallments().get(0);
                    Money sum = running.add(installment.getInterest().add(installment.getFees()));
                    installment.getDue().setTime(0L);
                    return sum;
                }
            }
            """;

    @Test
    public void test() {
        TypeInfo x = javaInspector.parse("a.b.X", INPUT);
        List<Info> ao = prepWork(x);
        new IteratingAnalyzerImpl(javaInspector, new IteratingAnalyzerImpl.ConfigurationBuilder().setMaxIterations(30)
                .setModificationViaReachability(true).setFinishPessimistically(true).build()).analyze(ao);
        TypeInfo money = x.findSubType("Money");
        assertTrue(x.findSubType("Dto").getFieldByName("loan", true).analysis()
                        .getOrNull(PropertyImpl.UNMODIFIED_FIELD, ValueImpl.BoolImpl.class).isTrue(),
                "Dto.loan reported modified; total only changes a Date of an installment in Dto.installments");
        assertTrue(money.getFieldByName("currency", true).analysis()
                        .getOrNull(PropertyImpl.UNMODIFIED_FIELD, ValueImpl.BoolImpl.class).isTrue(),
                "Money.currency reported modified; it is final and Cur has no method that changes it");
        assertTrue(money.findUniqueMethod("add", 1).analysis()
                        .getOrNull(PropertyImpl.NON_MODIFYING_METHOD, ValueImpl.BoolImpl.class).isTrue(),
                "Money.add reported modifying; it returns new Money(currency, amount.add(money.amount))");
    }
}
