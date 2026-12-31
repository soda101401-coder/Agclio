package com.agclio.data.session

/** Only a positive native rejection is known not to have been accepted. */
fun nativeSideQuestionWasRejected(error: Throwable): Boolean =
    (error as? SessionCommandFailure)?.notAccepted == true
