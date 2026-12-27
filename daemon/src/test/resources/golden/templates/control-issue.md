# jchaos Control Issue

This issue serves as the repository-level kill switch for the `jchaos` daemon.

## Usage
* Add the label **`jchaos-paused`** to pause all job dispatching immediately. Running containers will complete, but no new jobs will be started.
* Remove the label **`jchaos-paused`** to resume normal job dispatching.

This control is honored in both **production** and **stage** modes.