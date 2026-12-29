(() => {
  const form = document.getElementById("annual-cost-period");
  if (!form) return;
  const period = document.getElementById("spending-window");
  const month = document.getElementById("spending-month");
  const field = document.getElementById("spending-month-field");
  const sync = () => {
    const monthly = period.value === "MONTH";
    field.hidden = !monthly;
    month.disabled = !monthly;
    month.required = monthly;
  };
  sync();
  document.getElementById("annual-cost-period-submit").hidden = true;
  period.addEventListener("change", () => {
    sync();
    if (period.value === "MONTH") {
      month.value = "";
      month.focus();
    } else {
      form.requestSubmit();
    }
  });
  month.addEventListener("change", () => {
    if (month.value) form.requestSubmit();
  });
})();
