# Verify history reprocessing (#438)

Open **History**, then tap a saved dictation. **Saved raw** and **Saved cleaned**
each have their own Copy button when text is available. A legacy cleaned-only
entry still supports comparison and copying its saved cleanup. The saved entry's
paid fallback appears when recorded in history.

- **Rerun cleanup** opens the style picker and then the provider picker. Pick
  **On-device** with an installed compatible model for an offline run. Natural
  works with either local model profile. Casual requires a generic light-cleanup
  model. Styled rewrites require cloud cleanup.
- **Translate** offers languages configured in Cleanup settings. Choose one
  eligible cloud provider. Each cloud action shows the executable destination and
  asks for confirmation before sending. To check decline, choose **Cancel**.
- A result appears in the detail view with the route used. A partial result
  identifies how many sections were processed and keeps raw text for the rest.
  **Copy result** is explicit. Closing the view discards its temporary result.
- **Cancel reprocessing** abandons the current attempt. **Delete transcript** in
  details and long-press in the history list both lead to deletion confirmation.
  Turning off **Save dictation history** closes the viewer and cancels any
  reprocessing. If you choose **Keep history**, tap **Dictation history** on the
  History screen to compare, copy, or delete those entries. Reprocessing stays
  disabled while saving is off.

The existing Cloud cleanup switch and one-time off-device consent gate apply to
history actions. Each confirmation covers one selected provider, model, and
endpoint. The base branch and combined integration expose no application-level
Private mode state. The viewer gate accepts an injected Private denial, which
the regression tests exercise alongside retention. Saved history uses the
existing JSON-lines schema. Use **Add correction** in the same saved entry to select a heard phrase and confirm a vocabulary correction.

## Seed the owner's isolated offline emulator

Use a fresh, disposable emulator with the debuggable build and no personal data.
With that emulator offline, set its serial and append the two synthetic rows
below. The debug application ID is the same for both flavors. These are owner
smoke steps.

```sh
serial=emulator-XXXX
adb -s "$serial" shell -T "run-as com.trevornk.ramblr sh -c 'mkdir -p files && cat >> files/dictation_history.jsonl'" <<'JSONL'
{"timestamp":1797480000000,"rawText":"Um we meet Tuesday at noon then review the synthetic checklist","cleanedText":"We meet Tuesday at noon, then review the synthetic checklist."}
{"timestamp":1797480001000,"cleanedText":"This synthetic legacy row has a saved cleanup."}
JSONL
```

Open History with **Save dictation history** enabled. Verify comparison on both
rows. To exercise an offline rerun, use an already installed on-device cleanup
model with an enabled local cleanup route, disable cloud cleanup, and choose
Natural on the first row. Close and reopen it to verify the originals are still
there. Turn history off with **Keep history**. Tap **Dictation history** and verify
that the kept rows can still be compared, copied, and deleted, and that cleanup
and translation are disabled with a reason.
