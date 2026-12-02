/**
 * Failure classification of a finished job container (architecture 7.5.1, 7.5.2): a pure function of the exit code, the
 * OOM flag, the state of {@code result.json} and the last events of {@code bob.jsonl}. Implemented in WP2.4.
 */
package jchaos.supervisor.classify;
