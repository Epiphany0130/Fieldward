package com.fieldward.mentor;

/** No implementation is registered in the application. The isolated demo supplies a bounded scope. */
interface ChatForgetAccess {
    Grant forAccount(long accountId);
    record Grant(String request, ForgetRequestService.Scope scope) {}
}
