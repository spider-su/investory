(() => {
  function openLinkedDetails(hash) {
    if (!hash) return;
    document.getElementById(hash.slice(1))?.closest("details")?.setAttribute("open", "");
  }
  openLinkedDetails(window.location.hash);
  document.querySelectorAll("[data-open-bank-details]").forEach(link => {
    link.addEventListener("click", () => openLinkedDetails(link.hash));
  });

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
    button.addEventListener("click", () => choose(button.dataset.bankGroup.split(",")));
  });
  document.querySelectorAll("[data-bank-original]").forEach(button => {
    button.addEventListener("click", () => {
      choose([button.dataset.bankBooking]);
      originalSearch.value = "";
      searchOriginal("", button.dataset.bankOriginal);
      document.getElementById("bank-bulk-classification").value = "";
      document.getElementById("bank-bulk-classification").focus();
    });
  });
})();
