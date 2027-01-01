package com.smartbox.investory.ui.longterm;

import com.smartbox.investory.longterm.api.BondReinvestments;
import java.math.BigDecimal;
import java.time.LocalDate;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class BondReinvestmentController {
  private final BondReinvestments drafts;

  public BondReinvestmentController(BondReinvestments drafts) {
    this.drafts = drafts;
  }

  @GetMapping("/portfolios/{portfolioId}/long-term-assets/reinvestments")
  public String list(@PathVariable Long portfolioId, Model model) {
    model.addAttribute("portfolioId", portfolioId);

    model.addAttribute("bonds", drafts.sources(portfolioId));
    return "bond-reinvestments";
  }

  @PostMapping("/portfolios/{portfolioId}/long-term-assets/reinvestments/{bondId}")
  public String save(
      @PathVariable Long portfolioId,
      @PathVariable Long bondId,
      @RequestParam BigDecimal value,
      @RequestParam BigDecimal rate,
      @RequestParam LocalDate maturity,
      RedirectAttributes flash) {
    try {
      drafts.save(portfolioId, bondId, value, rate.movePointLeft(2), maturity);
      flash.addFlashAttribute("message", "Draft saved. Holdings unchanged.");
    } catch (IllegalArgumentException
        | IllegalStateException
        | java.util.NoSuchElementException ex) {
      flash.addFlashAttribute(
          "error", "Could not save draft. Check the bond, amount, yield and maturity.");
    }
    return "redirect:/portfolios/" + portfolioId + "/long-term-assets/reinvestments";
  }

  @PostMapping("/portfolios/{portfolioId}/long-term-assets/reinvestments/{bondId}/confirm")
  public String confirm(
      @PathVariable Long portfolioId, @PathVariable Long bondId, RedirectAttributes flash) {
    try {
      drafts.confirm(portfolioId, bondId);
      flash.addFlashAttribute("message", "Reinvestment confirmed.");
    } catch (IllegalArgumentException | java.util.NoSuchElementException ex) {
      flash.addFlashAttribute(
          "error", "Cannot confirm. Check maturity and available cash in the bond currency.");
    }
    return "redirect:/portfolios/" + portfolioId + "/long-term-assets/reinvestments";
  }
}
