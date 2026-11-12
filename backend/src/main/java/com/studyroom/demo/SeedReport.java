package com.studyroom.demo;

import java.util.List;

/**
 * What one seeding run did. The counts cover the demo catalog only.
 *
 * @param roomsCreated           demo rooms written by this run
 * @param roomsAlreadyPresent    demo room codes that were already taken; those rooms were left alone
 * @param seatsCreated           seats written by this run, all in rooms it created
 * @param accountsCreated        demo accounts written by this run
 * @param accountsAlreadyPresent demo emails that already had an account; those were left alone
 * @param conflicts              existing records that differ from the demo definition, as log messages
 */
record SeedReport(int roomsCreated, int roomsAlreadyPresent, int seatsCreated, int accountsCreated,
        int accountsAlreadyPresent, List<String> conflicts) {

    SeedReport {
        conflicts = List.copyOf(conflicts);
    }
}
