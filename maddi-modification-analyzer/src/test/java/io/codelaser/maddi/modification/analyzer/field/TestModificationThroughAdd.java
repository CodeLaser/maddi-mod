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
        run(INPUT);
    }

    // 'this', when there is nothing to add: the result is one of two objects, of which one is created
    @Test
    public void returnsThisOrNew() {
        run(INPUT.replace("Money add(Money money) { return", "Money add(Money money) { if (money == null) return this; return"));
    }

    // closer to the method in Mifos: LoanBusinessService.applyDailyInterestRates
    @Language("java")
    private static final String MIFOS = """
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
                    Money(Cur currency) { this(currency, new BigDecimal(0)); }
                    Money(Cur currency, Double amount) { this(currency, new BigDecimal(amount)); }
                    Money(Cur currency, BigDecimal amount) {
                        if (currency == null) throw new NullPointerException();
                        this.currency = currency;
                        this.amount = amount;
                    }
                    BigDecimal getAmount() { return amount; }
                    Cur getCurrency() { return currency; }
                    Money add(Money money) {
                        if (money == null) return this;
                        check(this, money);
                        return new Money(currency, amount.add(money.getAmount()));
                    }
                    Money subtract(Money money) {
                        if (money == null) return this;
                        check(this, money);
                        return new Money(money.getCurrency(), amount.subtract(money.getAmount()));
                    }
                    private static void check(Money m1, Money m2) {
                        if (!m1.getCurrency().getId().equals(m2.getCurrency().getId())) throw new IllegalArgumentException();
                    }
                }
                static class Installment {
                    private Date due;
                    private Money principal;
                    private Money interest;
                    private Money fees;
                    private Money miscFees;
                    private Money totalValue;
                    Date getDue() { return due; }
                    Money getFees() { return fees; }
                    Money getMiscFees() { return miscFees; }
                    Money getTotalValue() { return totalValue; }
                    Cur getCurrency() { return principal.getCurrency(); }
                    void setTotalValue(Money total) { this.totalValue = total; }
                    void setPrincipal(Money principal) { this.principal = principal; }
                    void setInterest(Money interest) { this.interest = interest; }
                    void setPrincipalAndInterest(Money interest, Money principal) { setPrincipal(principal); setInterest(interest); }
                }
                static class Dto {
                    private Date disbursement;
                    private Money loan;
                    private List<Installment> installments;
                    Dto(Money loan, List<Installment> installments) { this.loan = loan; this.installments = installments; }
                    Date getDisbursement() { return disbursement; }
                    Money getLoan() { return loan; }
                    List<Installment> getInstallments() { return installments; }
                }
                static long days(Date d1, Date d2) { d1.setTime(0L); d2.setTime(0L); return d1.getTime() - d2.getTime(); }
                static void total(Dto dto, boolean flat) {
                    Money outstanding = dto.getLoan();
                    Money running = new Money(dto.getLoan().getCurrency());
                    Date initial = dto.getDisbursement();
                    int i, n;
                    for (i = 0, n = dto.getInstallments().size(); i < n - 1; i++) {
                        Installment installment = dto.getInstallments().get(i);
                        Date current = installment.getDue();
                        long duration = days(current, initial);
                        Money fees = installment.getFees();
                        Money interest = interest(outstanding, installment, duration);
                        Money misc = installment.getMiscFees();
                        Money total = installment.getTotalValue();
                        Money principal = total.subtract(interest.add(fees).add(misc));
                        installment.setPrincipalAndInterest(interest, principal);
                        initial = current;
                        if (!flat) outstanding = outstanding.subtract(principal);
                        running = running.add(principal);
                    }
                    Installment last = dto.getInstallments().get(i);
                    long duration = days(last.getDue(), initial);
                    Money interest = interest(outstanding, last, duration);
                    Money fees = last.getFees();
                    Money principal = dto.getLoan().subtract(running);
                    Money total = principal.add(interest).add(fees);
                    last.setTotalValue(total);
                    last.setPrincipalAndInterest(interest, principal);
                }
                private static Money interest(Money outstanding, Installment installment, long duration) {
                    Double d = duration * outstanding.getAmount().doubleValue();
                    return new Money(installment.getCurrency(), d);
                }
            }
            """;

    @Test
    public void mifos() {
        run(MIFOS);
    }

    private void run(String input) {
        TypeInfo x = javaInspector.parse("a.b.X", input);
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
