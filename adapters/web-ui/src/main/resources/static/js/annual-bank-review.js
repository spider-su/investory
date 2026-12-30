(() => {
  function openLinkedDetails(hash) {
    if (!hash) return;
    let detail = document.getElementById(hash.slice(1))?.closest("details");
    while (detail) {
      detail.open = true;
      detail = detail.parentElement.closest("details");
    }
  }
  openLinkedDetails(window.location.hash);
  window.addEventListener("hashchange", () => openLinkedDetails(window.location.hash));
  document.querySelectorAll("[data-open-bank-details]").forEach(link => {
    link.addEventListener("click", () => openLinkedDetails(link.hash));
  });

  const importForm = document.getElementById("bank-statement-form");
  if (importForm) {
    const preview = document.getElementById("bank-preview-statement");
    const output = document.getElementById("bank-statement-preview");
    const submit = document.getElementById("bank-import-statement");
    const revision = importForm.elements.previewRevision;
    let pending;
    function resetPreview() {
      pending?.abort();
      revision.value = "";
      submit.disabled = true;
      output.hidden = true;
    }
    preview.hidden = false;
    resetPreview();
    importForm.elements.file.addEventListener("change", resetPreview);
    importForm.elements.accountId.addEventListener("change", resetPreview);
    importForm.addEventListener("submit", event => {
      if (!revision.value) event.preventDefault();
    });
    preview.addEventListener("click", async () => {
      if (!importForm.reportValidity()) return;
      resetPreview();
      const request = new AbortController();
      pending = request;
      output.hidden = false;
      output.textContent = "Checking the statement…";
      try {
        const response = await fetch(importForm.dataset.previewUrl, {
          method: "POST",
          body: new FormData(importForm),
          headers: {"Accept": "application/json"},
          signal: request.signal
        });
        const data = await response.json();
        if (request.signal.aborted) return;
        if (!response.ok) {
          output.textContent = data.conflict || "Cannot preview this statement.";
          return;
        }
        const account = data.accountName || `Account ${data.accountId}`;
        output.textContent = `${account} (${data.currency}), ${data.from} to ${data.through}: `
          + `${data.newBookings} new bookings, ${data.duplicateBookings} duplicate bookings.`;
        revision.value = data.revision;
        submit.disabled = false;
      } catch (error) {
        if (!request.signal.aborted) output.textContent = "Preview failed. Try again before importing.";
      }
    });
  }

  const form = document.getElementById("bank-bulk-actions");
  if (!form) return;

  const boxes = [...document.querySelectorAll("[form='bank-bulk-actions'][name='selected']")];
  const everyKey = form.dataset.filtered.split(",").filter(Boolean);
  const selected = new Set();
  const extra = document.getElementById("bank-off-page-selection");
  const count = document.getElementById("bank-selection-count");
  const original = document.getElementById("bank-related-row");
  const originalSearch = document.getElementById("bank-original-search");
  const results = document.getElementById("bank-original-result");
  const status = document.getElementById("bank-original-status");
  const purpose = document.getElementById("bank-bulk-classification");
  const purposeFields = [...form.querySelectorAll("[data-bank-purpose]")];
  let lookup;
  let searchTimer;

  function resetOriginal() {
    lookup?.abort();
    clearTimeout(searchTimer);
    original.value = "";
    results.replaceChildren();
    results.hidden = true;
    status.textContent = "";
  }

  function showPurpose() {
    const value = purpose.value || "KEEP";
    purposeFields.forEach(section => {
      const visible = section.dataset.bankPurpose.split(" ").includes(value);
      section.hidden = !visible;
      section.querySelectorAll("input, select").forEach(input => {
        input.disabled = !visible;
        if (!visible) {
          if (input.type === "checkbox") input.checked = false;
          else input.value = "";
        }
      });
    });
    if (!["REFUND", "REIMBURSEMENT", "REVERSAL"].includes(value)) resetOriginal();
  }
  purpose.addEventListener("change", showPurpose);
  showPurpose();

  function refresh() {
    resetOriginal();
    const onPage = new Set(boxes.map(box => box.value));
    boxes.forEach(box => { box.checked = selected.has(box.value); });
    extra.replaceChildren(...[...selected].filter(key => !onPage.has(key)).map(key => {
      const input = document.createElement("input");
      input.type = "hidden";
      input.name = "selected";
      input.value = key;
      return input;
    }));
    count.textContent = `${selected.size} selected`;
  }

  function choose(keys) {
    selected.clear();
    keys.forEach(key => selected.add(key));
    refresh();
  }

  boxes.forEach(box => box.addEventListener("change", () => {
    if (box.checked) selected.add(box.value);
    else selected.delete(box.value);
    refresh();
  }));
  const selectAll = document.getElementById("bank-select-filtered");
  const clearSelection = document.getElementById("bank-clear-selection");
  selectAll.addEventListener("click", () => choose(everyKey));
  clearSelection.addEventListener("click", () => choose([]));
  selectAll.disabled = false;
  clearSelection.disabled = false;
  async function searchOriginal(query, exact) {
    if (selected.size !== 1) {
      status.textContent = "Select one adjustment booking before searching.";
      return;
    }
    const request = new AbortController();
    lookup = request;
    const url = new URL(form.dataset.originalSearch, window.location.href);
    url.searchParams.set("booking", [...selected][0]);
    if (exact) url.searchParams.set("original", exact);
    else url.searchParams.set("query", query);
    try {
      const response = await fetch(url, {signal: request.signal, headers: {"Accept": "application/json"}});
      if (!response.ok) throw new Error(`Search failed: ${response.status}`);
      const matches = await response.json();
      if (request.signal.aborted) return;
      results.replaceChildren(new Option("Choose original", ""), ...matches.map(match => new Option(match.label, match.key)));
      results.hidden = matches.length === 0;
      status.textContent = matches.length ? `${matches.length} matches (up to 20).` : "No eligible originals found.";
      if (exact && matches.length === 1) {
        results.value = matches[0].key;
        original.value = matches[0].key;
      }
    } catch (error) {
      if (error.name !== "AbortError") status.textContent = "Original search failed. Try again.";
    }
  }
  originalSearch.addEventListener("input", () => {
    resetOriginal();
    const query = originalSearch.value.trim();
    if (query.length >= 2) searchTimer = setTimeout(() => searchOriginal(query), 250);
  });
  results.addEventListener("change", () => { original.value = results.value; });
  document.querySelectorAll("[data-bank-group]").forEach(button => {
    button.addEventListener("click", () => {
      choose(button.dataset.bankGroup.split(","));
      purpose.focus();
    });
  });
  document.querySelectorAll("[data-bank-original]").forEach(button => {
    button.addEventListener("click", () => {
      choose([button.dataset.bankBooking]);
      originalSearch.value = "";
      purpose.value = "REFUND";
      showPurpose();
      searchOriginal("", button.dataset.bankOriginal);
      purpose.focus();
    });
  });
})();
