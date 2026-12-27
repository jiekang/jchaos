/**
 * The container supervisor: launching job containers, failure classification, attempt accounting and result
 * harvesting (architecture 7.5). {@link jchaos.supervisor.ContainerSupervisor#tick} is not scheduled here: the
 * {@link jchaos.dispatch.Dispatcher} owns the loop.
 */
package jchaos.supervisor;
