package com.shinpstudio.shogireviewoverlay;

import org.junit.Test;

public class ReviewInputSessionTest {
    @Test public void rebindingThePanelPreservesBothSelections() {
        var session = new ReviewInputSession();
        if (session.isChecked() || session.permit() != null) throw new AssertionError();
        session.setChecked(false);
        if (session.isChecked()) throw new AssertionError();
        session.setChecked(true);
        var original = session.permit();
        for (int i = 0; i < 20; i++) {
            session.setChecked(session.isChecked());
            if (!session.isChecked() || original == null || original != session.permit()) throw new AssertionError();
        }
    }

    @Test public void uncheckingAndRecheckingCannotAuthorizeAnOldRequest() {
        var session = new ReviewInputSession();
        session.setChecked(true);
        var previous = session.permit();
        session.setChecked(false);
        if (session.permit() != null) throw new AssertionError();
        session.setChecked(true);
        if (session.permit() == null || session.permit() == previous) throw new AssertionError();
    }

    @Test public void stopDisarmsAndLateListenersCannotAffectANewSession() {
        var old = new ReviewInputSession();
        old.setChecked(true);
        var previous = old.permit();
        old.close();
        var next = new ReviewInputSession();
        old.setChecked(true);
        if (old.isChecked() || next.isChecked()) throw new AssertionError();
        next.setChecked(true);
        old.close();
        if (!next.isChecked() || previous == next.permit()) throw new AssertionError();
    }
}
