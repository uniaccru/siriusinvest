package ru.bank.risk;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

class DecisionPropertiesTest {

    @Property
    boolean worstIsCommutative(@ForAll Decision a, @ForAll Decision b) {
        return Decision.worst(a, b) == Decision.worst(b, a);
    }

    @Property
    boolean worstIsAssociative(@ForAll Decision a, @ForAll Decision b, @ForAll Decision c) {
        return Decision.worst(Decision.worst(a, b), c) == Decision.worst(a, Decision.worst(b, c));
    }

    @Property
    boolean worstIsIdempotent(@ForAll Decision a) {
        return Decision.worst(a, a) == a;
    }

    @Property
    boolean allowIsTheNeutralElement(@ForAll Decision a) {
        return Decision.worst(a, Decision.ALLOW) == a;
    }

    @Property
    boolean denyAbsorbsEveryDecision(@ForAll Decision a) {
        return Decision.worst(a, Decision.DENY) == Decision.DENY;
    }

    @Property
    boolean worstIsNeverLessStrictThanItsArguments(@ForAll Decision a, @ForAll Decision b) {
        Decision worst = Decision.worst(a, b);
        return worst.ordinal() >= a.ordinal() && worst.ordinal() >= b.ordinal();
    }
}
