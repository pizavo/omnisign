package cz.pizavo.omnisign.cli

import cz.pizavo.omnisign.domain.model.config.RenewalJob

/**
 * What a run of this job does with a document below B-LT, one without long-term validation material, as
 * `schedule job add` and `schedule job list` print it. A job that skips such documents names the option it was
 * given for that, since the chance to promote them ends when their signing certificates expire.
 */
fun RenewalJob.belowLtText(): String = if (promoteBelowLt) "promoted to B-LTA" else "skipped (--no-promote)"
