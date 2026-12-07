package com.resilientpay.payment.service;

import com.resilientpay.payment.fsm.ActionType;

/** One business side effect named by the FSM. */
interface ActionHandler {

    /**
     * Returns the action this handler implements.
     *
     * @return action type
     */
    ActionType type();

    /**
     * Applies the action inside the caller's transaction.
     *
     * @param context decision context
     */
    void execute(ActionContext context);
}
