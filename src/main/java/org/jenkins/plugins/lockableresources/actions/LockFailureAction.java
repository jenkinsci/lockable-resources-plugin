/*
 * The MIT License
 *
 * See the "LICENSE.txt" file for full copyright and license information.
 */
package org.jenkins.plugins.lockableresources.actions;

import hudson.model.InvisibleAction;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Marks a Freestyle or matrix build that could not lock its resources when it started, so its build
 * steps do not run without them (see {@code LockRunListener#setUpEnvironment}).
 */
@Restricted(NoExternalUse.class)
public final class LockFailureAction extends InvisibleAction {}
