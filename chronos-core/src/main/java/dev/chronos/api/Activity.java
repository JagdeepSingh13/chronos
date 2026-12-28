package dev.chronos.api;

import dev.chronos.core.StepOutcome;

/** The host supplies the implementation. Its name matches StepSpec.Call.handler. */
public interface Activity {

    String name();
    
    StepOutcome execute(ActivityContext context);

}
